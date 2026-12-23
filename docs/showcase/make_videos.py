from PIL import Image,ImageDraw,ImageFont
from pathlib import Path
import math,subprocess
from functools import lru_cache
p=Path(__file__).parent/'assets'
F='/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc'; B='/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc'
@lru_cache(maxsize=None)
def font(s,b=False):return ImageFont.truetype(B if b else F,s,index=2)
def render(key,title,desc,steps):
 W,H=960,540
 for i in range(3):
  t=i*3;j=i;inner=0
  im=Image.new('RGB',(W,H),'#0b1424');d=ImageDraw.Draw(im)
  for x in range(0,W,40):d.line((x,0,x,H),fill='#112033',width=1)
  for y in range(0,H,40):d.line((0,y,W,y),fill='#112033',width=1)
  def box(coords,r,fill,outline=None):d.rounded_rectangle(coords,r,fill=fill,outline=outline,width=2 if outline else 1)
  def txt(x,y,s,size=20,col='#e7f0fc',bold=False):d.text((x,y),s,font=font(size,bold),fill=col)
  box((28,24,260,61),18,'#1c293a');txt(45,31,'模拟流程 · 非真机实录',18,'#9de4d9',True)
  txt(40,105,title,36,'#eef8ff',True);txt(40,165,desc,20,'#a9bed1')
  for k,(head,lines,color) in enumerate(steps):
   y=235+k*77;active=(k==j)
   box((40,y,456,y+60),12,'#163342' if active else '#142237','#47e8bf' if active else '#26364b')
   txt(58,y+12,f'{k+1:02d}',20,'#57e6c4' if active else '#7489a4',True)
   txt(112,y+12,head,23,'#effbff' if active else '#a1b5cd',active)
  # phone mock
  box((540,38,889,500),40,'#080e18','#36526b');box((554,50,875,486),31,'#edf5ed')
  box((654,57,774,76),10,'#080e18');txt(574,83,'OpenHand  /  演示',18,'#174f4a',True)
  head,lines,color=steps[j]
  box((574,117,855,158),10,color);txt(590,124,head,23,'#ffffff',True)
  for k,line in enumerate(lines):
   yy=182+k*57
   box((574,yy,855,yy+49),9,'#ffffff','#c7d8d3')
   txt(588,yy+10,line,18,'#163d39')
  txt(576,440,'示意界面 · 不操作实际手机',15,'#294e49')
  box((40,495,455,505),4,'#253b51');box((40,495,int(40+415*(t/9)),505),4,'#53d8ba')
  if i==0:im.save(p/(key+'.jpg'),quality=88)
  im.save(p/(key+str(i)+".png"))
render('workflow','一句话，交给助手','把普通任务拆解成可核验步骤',[
 ('输入任务',['打开计算器','输入 12 + 8','由本人保持监督'],'#15786f'),
 ('读取与规划',['读取可交互控件','模型规划下一步','本地检查动作边界'],'#15786f'),
 ('执行与反馈',['核对目标控件','执行允许的操作','返回执行记录'],'#15786f')])
render('safety','敏感动作，先停下来','验证码、密码与付款不能交给 AI',[
 ('发现敏感页面',['读取当前状态','识别安全提示','本地第一阶段检查'],'#15786f'),
 ('风险暂停',['检测到敏感动作','停止自动执行','等待本人手动处理'],'#c65b53'),
 ('随时人工急停',['悬浮控制条','点急停或撤销权限','不自动输入凭据'],'#c65b53')])
render('setup','三步完成首次体验','建议在无重要账号的备用安卓机',[
 ('安装与授权',['安装正式 APK','开启无障碍服务','允许悬浮窗（推荐）'],'#15786f'),
 ('选择离线演示',['勾选离线演示模式','保存配置','输入：测试通道'],'#15786f'),
 ('开始执行',['开始执行','检查成功或失败反馈','再配置模型服务'],'#15786f')])
