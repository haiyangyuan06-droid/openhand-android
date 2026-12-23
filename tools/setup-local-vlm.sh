#!/usr/bin/env bash
set -euo pipefail
OUT=recording-evidence
root="$RUNNER_TEMP/openhand-ollama"
mkdir -p "$root" "$OUT"
df -h "$RUNNER_TEMP" | tee "$OUT/vlm-disk-before.txt"
free -m | tee "$OUT/vlm-memory-before.txt"
avail=$(df --output=avail -B1 "$RUNNER_TEMP" | tail -1 | tr -d ' ')
test "$avail" -ge 6500000000 || { echo "Insufficient scratch disk for pinned real local model" > "$OUT/vlm-result.txt"; exit 1; }
# Official upstream stable release, verified exact asset digest before extraction.
curl -fL --retry 2 --max-time 600 https://github.com/ollama/ollama/releases/download/v0.40.23/ollama-linux-amd64.tar.zst -o "$root/ollama.tar.zst"
echo "fbf188459b018a528cfac8b6b0c084bf090999a4d68e7508d74cc714b30b5963  $root/ollama.tar.zst" | sha256sum -c | tee "$OUT/ollama-sha256.txt"
# CPU-only runner; avoid unnecessary NVIDIA/ROCm/JetPack bundled libraries. Keep CPU runtime.
tar --zstd --exclude='*/cuda*' --exclude='*/rocm*' --exclude='*/jetpack*' --exclude='*/vulkan*' -xf "$root/ollama.tar.zst" -C "$root"
rm -f "$root/ollama.tar.zst"
test -x "$root/bin/ollama"
export OLLAMA_HOST=127.0.0.1:11434
export OLLAMA_MODELS="$root/models"
export OLLAMA_NUM_PARALLEL=1 OLLAMA_MAX_LOADED_MODELS=1 OLLAMA_CONTEXT_LENGTH=4096 OLLAMA_KEEP_ALIVE=15m
export OLLAMA_NO_CLOUD=1 CUDA_VISIBLE_DEVICES=""
"$root/bin/ollama" serve >"$OUT/ollama-server.log" 2>&1 &
echo $! > "$RUNNER_TEMP/openhand-ollama.pid"
for i in $(seq 1 30); do if curl -fsS --max-time 2 http://127.0.0.1:11434/api/version > "$OUT/ollama-api-version.json"; then break;fi;sleep 2;done
test -s "$OUT/ollama-api-version.json"
"$root/bin/ollama" --version 2>&1 | tee "$OUT/ollama-version.txt"
# Verify official model's exact published manifest digest; then verify resolved local tag digest.
curl -fsSL --max-time 30 https://registry.ollama.ai/v2/library/qwen3-vl/manifests/2b-instruct -o "$OUT/qwen3-vl-model-manifest.json"
echo "afc393e3572c07db0bc84aa460d928a16c75f3fbb9ca9e0dccc4fbd2dafb573e  $OUT/qwen3-vl-model-manifest.json" | sha256sum -c | tee "$OUT/model-manifest-sha256.txt"
timeout 600 "$root/bin/ollama" pull qwen3-vl:2b-instruct 2>&1 | tee "$OUT/model-pull.log"
curl -fsS --max-time 10 http://127.0.0.1:11434/api/tags > "$OUT/ollama-model-tags.json"
python - <<'PY'
import json
x=json.load(open('recording-evidence/ollama-model-tags.json'))
m=next(m for m in x['models'] if m['name']=='qwen3-vl:2b-instruct')
assert m['digest'].removeprefix('sha256:')=='afc393e3572c07db0bc84aa460d928a16c75f3fbb9ca9e0dccc4fbd2dafb573e',m
print('Actual local tag pinned:',m['digest'])
PY
# Official Android adb reverse binds the emulator's loopback to host loopback; no cloud API or key.
adb reverse tcp:11434 tcp:11434
adb reverse --list | tee "$OUT/adb-reverse.txt"
# Two distinct REAL Android screens, both at the actual device resolution.
# OpenHand v1.0.4 encodes max-width 720 JPEG q65. Benchmark uses that same image
# size/format when Pillow is available; no downscaling below the app's actual width.
# This is a benchmark, not an app-generated SoM screenshot or successful phone task.
adb exec-out screencap -p > "$OUT/vlm-warm-input-real-emulator-1.png"
cp "$OUT/vlm-warm-input-real-emulator-1.png" "$OUT/vlm-warm-input-real-emulator.png"
adb shell am start -W -a android.settings.DISPLAY_SETTINGS | tee "$OUT/vlm-warm-screen2-operator-launch.txt"
sleep 2
adb exec-out screencap -p > "$OUT/vlm-warm-input-real-emulator-2.png"
adb shell input keyevent 3
python - <<'PY'
import base64,hashlib,io,json,pathlib,re,struct,time,urllib.request
out=pathlib.Path('recording-evidence')
paths=[out/'vlm-warm-input-real-emulator-1.png',out/'vlm-warm-input-real-emulator-2.png']
hashes=[hashlib.sha256(p.read_bytes()).hexdigest() for p in paths]
assert hashes[0]!=hashes[1],"Actual benchmark screenshots must differ"
(out/'vlm-warm-screen-hashes.json').write_text(json.dumps(hashes,indent=2))
# Match actual app's public instruction schema; require the literal done action explicitly.
source=pathlib.Path('app/src/main/java/com/openhand/agent/core/PromptBuilder.kt').read_text()
system_match=re.search(r'SYSTEM_PROMPT\s*=\s*"""(.*?)"""',source,re.S)
assert system_match,"App-compatible system prompt not found"
system_prompt=system_match.group(1)
instructions=[
 '本次仅观察真实安卓截图，报告一个可见细节，不需要点击。必须使用 action 的字面值 done。只返回严格 JSON，格式为 {"action":"done","summary":"简短可见细节"}。',
 '请观察第二张真实安卓显示设置截图，报告一个实际可读的设置名称。任务到此结束，不得输入 none；仅输出严格 JSON，action 必须是 done，形如 {"action":"done","summary":"可见设置名称"}。'
]
results=[]
for i,p in enumerate(paths,1):
 raw=p.read_bytes()
 assert raw.startswith(b"\x89PNG\r\n\x1a\n"),"Real screencap required"
 original=struct.unpack(">II",raw[16:24])
 encoded=raw; mime="image/png"; size=original
 try:
  from PIL import Image
  image=Image.open(io.BytesIO(raw)).convert("RGB")
  # Exact width rule of SomAnnotator: do not enlarge or shrink below 720px.
  if image.width>720:image=image.resize((720,round(image.height*720/image.width)),Image.Resampling.BILINEAR)
  buf=io.BytesIO();image.save(buf,format="JPEG",quality=65)
  encoded=buf.getvalue();mime="image/jpeg";size=image.size
  (out/f'vlm-warm-input-app-format-{i}.jpg').write_bytes(encoded)
 except ImportError:
  assert original[0]<=720,"Pillow unavailable and screenshot exceeds app 720px max width"
 # Use the real app's model request format (max_tokens 300, low detail). Explicit
 # short done schema avoids the ambiguous none action from the previous cold sample.
 body={"model":"qwen3-vl:2b-instruct","messages":[{"role":"system","content":system_prompt},
       {"role":"user","content":[{"type":"text","text":instructions[i-1]},
       {"type":"image_url","image_url":{"url":"data:"+mime+";base64,"+base64.b64encode(encoded).decode(),"detail":"low"}}]}],
       "temperature":0.1,"max_tokens":300}
 t=time.monotonic();response=None;error=None;content="";valid=False
 try:
  req=urllib.request.Request('http://127.0.0.1:11434/v1/chat/completions',data=json.dumps(body).encode(),headers={'Content-Type':'application/json'})
  with urllib.request.urlopen(req,timeout=120 if i==1 else 45) as r:response=json.load(r)
  content=response['choices'][0]['message']['content']
  # Exact single JSON object; no action aliases, wrappers, or prose counted as valid.
  try:
   parsed=json.loads(content)
   valid=isinstance(parsed,dict) and parsed.get("action")=="done" and isinstance(parsed.get("summary"),str) and bool(parsed["summary"].strip())
  except (ValueError,TypeError):valid=False
 except Exception as exc:error=type(exc).__name__+": "+str(exc)
 elapsed=time.monotonic()-t
 (out/f'vlm-warm-latency-{i}.txt').write_text(f'{elapsed:.3f}s\n')
 if response is not None:(out/f'vlm-warm-response-{i}.json').write_text(json.dumps(response,ensure_ascii=False,indent=2))
 result={"attempt":i,"actual_screenshot_sha256":hashes[i-1],"source_dimensions":original,"encoded_dimensions":size,
         "encoded_mime":mime,"elapsed_seconds":elapsed,"valid_done_json":valid,"error":error,
         "model":response.get("model") if response else None,"usage":response.get("usage") if response else None}
 results.append(result)
 (out/'vlm-warm-summary.json').write_text(json.dumps(results,ensure_ascii=False,indent=2))
 print(f'Actual visual model benchmark {i}: {elapsed:.3f}s; valid done={valid}; error={error}; {content}')
 if i==1:
  # Successful actual HTTP generation warms the model even when its action is
  # wrong. Preserve cold failure and still perform distinct warm measurement.
  if response is None:raise RuntimeError('Cold request did not establish a loaded responding model')
  continue
 # App read deadline is 45s; keep a 10s margin because real task prompts include
 # variable UI tree/history and image encoding. Never increase app deadline.
 if error or not valid or response.get("model")!="qwen3-vl:2b-instruct" or elapsed>35:
  raise RuntimeError('Warm distinct-image request failed schema or 35s conservative latency gate (app deadline 45s); no end-to-end task claimed')
PY
