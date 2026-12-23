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
adb exec-out screencap -p > "$OUT/vlm-warm-input-real-emulator.png"
python - <<'PY'
import base64,json,time,urllib.request,pathlib,re
out=pathlib.Path('recording-evidence')
img=base64.b64encode((out/'vlm-warm-input-real-emulator.png').read_bytes()).decode()
body={"model":"qwen3-vl:2b-instruct","messages":[{"role":"system","content":"You are a visual assistant. Respond with one JSON object only."},{"role":"user","content":[{"type":"text","text":"Look at this Android screenshot. Return one JSON object with action done and a short summary of an observable visual detail."},{"type":"image_url","image_url":{"url":"data:image/png;base64,"+img}}]}],"temperature":0.1,"max_tokens":60}
for attempt in (1,2):
 t=time.monotonic()
 req=urllib.request.Request('http://127.0.0.1:11434/v1/chat/completions',data=json.dumps(body).encode(),headers={'Content-Type':'application/json'})
 with urllib.request.urlopen(req,timeout=120 if attempt==1 else 40) as r:
  response=json.load(r)
 elapsed=time.monotonic()-t
 (out/f'vlm-warm-response-{attempt}.json').write_text(json.dumps(response,ensure_ascii=False,indent=2))
 (out/f'vlm-warm-latency-{attempt}.txt').write_text(f'{elapsed:.3f}s\n')
 content=response['choices'][0]['message']['content']
 m=re.search(r'\{.*\}',content,re.S)
 assert m and json.loads(m.group())['action']=='done',content
 print(f'Actual visual model warm request {attempt}: {elapsed:.3f}s; {content}')
 if attempt==2 and elapsed>35: raise RuntimeError('Warm vision latency exceeds app 45-second read timeout margin; no end-to-end task claimed')
PY
