"""Generate Stayora flowcharts from shared, editable node and edge definitions.

Requires Python and Pillow. No network, Graphviz or browser is required.
Sources: 项目方案.txt and Stayora-execution-plan.md (2026-11-28).
"""
from __future__ import annotations

import html
import json
import math
from pathlib import Path
import textwrap
import xml.etree.ElementTree as ET

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parent
W = 1680
INK, MUTED, LINE = '#172e4a', '#53677e', '#71869c'
COLORS = {
    'blue': ('#eff5ff', '#3b68b1'),
    'teal': ('#eaf8f5', '#168775'),
    'purple': ('#f2effb', '#7554b0'),
    'orange': ('#fff5e7', '#b97520'),
    'red': ('#fff0ee', '#bb5c4e'),
    'plain': ('#ffffff', '#71869c'),
}
FONTDIR = Path('C:/Windows/Fonts')
REG = FONTDIR / 'msyh.ttc'
BOLD = FONTDIR / 'msyhbd.ttc'
FONTS = {}


def font(size, bold=False):
    key = (size, bold)
    if key not in FONTS:
        FONTS[key] = ImageFont.truetype(str(BOLD if bold else REG), size)
    return FONTS[key]


def measure(s, size=19, bold=False):
    return font(size, bold).getlength(s)


def wrap(s, width, size=19, bold=False):
    result = []
    for paragraph in s.split('\n'):
        line = ''
        for c in paragraph:
            if line and measure(line + c, size, bold) > width:
                result.append(line)
                line = c
            else:
                line += c
        result.append(line)
    return result


class Figure:
    def __init__(self, key, title, subtitle, height):
        self.key, self.title, self.subtitle = key, title, subtitle
        self.height = height
        self.panels, self.nodes, self.edges, self.notes = [], [], [], []
        self.geometry_checks = []

    def panel(self, y, h, number, title, service):
        self.panels.append(dict(y=y, h=h, number=number, title=title, service=service))

    def node(self, key, x, y, w, h, title, body, service='', color='plain', detail=''):
        n = dict(key=key, x=x, y=y, w=w, h=h, title=title, body=body,
                 service=service, color=color, detail=detail or body.replace('\n', '；'))
        self.nodes.append(n)
        return n

    def edge(self, points, label='', color=LINE, dashed=False, lx=None, ly=None):
        self.edges.append(dict(points=points, label=label, color=color,
                               dashed=dashed, lx=lx, ly=ly))

    def note(self, x, y, w, text, color='blue', size=18):
        self.notes.append(dict(x=x, y=y, w=w, text=text, color=color, size=size))

    def render(self):
        scale = 1.5
        im = Image.new('RGB', (int(W * scale), int(self.height * scale)), '#f1f5f9')
        d = ImageDraw.Draw(im)
        svg = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{self.height}" viewBox="0 0 {W} {self.height}" role="img" aria-labelledby="{self.key}-title {self.key}-desc">',
               f'<title id="{self.key}-title">{html.escape(self.title)}</title>',
               f'<desc id="{self.key}-desc">{html.escape(self.subtitle)}。实线为业务调用或状态流转，虚线为异步事件或巡检。</desc>',
               '<style>text{font-family:"Microsoft YaHei","PingFang SC","Noto Sans CJK SC",sans-serif} .node{cursor:pointer} .node:focus .node-box,.node.selected .node-box{stroke:#172e4a;stroke-width:3} .edge-label{paint-order:stroke;stroke:#fff;stroke-width:7;stroke-linejoin:round}</style>',
               f'<rect width="{W}" height="{self.height}" fill="#f1f5f9"/>']

        def rect(x, y, w, h, fill, stroke=None, r=14):
            box = [round(x*scale), round(y*scale), round((x+w)*scale), round((y+h)*scale)]
            d.rounded_rectangle(box, radius=round(r*scale), fill=fill, outline=stroke, width=round(scale))
            svg.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{r}" fill="{fill}"' + (f' stroke="{stroke}"' if stroke else '') + '/>')

        def text(x, y, s, size=19, fill=INK, bold=False, anchor='start', outline=False):
            # y is the top edge, rather than an approximate text baseline.
            f = font(round(size*scale), bold)
            xx = x*scale
            if anchor == 'middle':
                xx -= f.getlength(s)/2
            elif anchor == 'end':
                xx -= f.getlength(s)
            d.text((xx, y*scale), s, font=f, fill=fill, anchor='lt',
                   stroke_width=round(3*scale) if outline else 0,
                   stroke_fill='#ffffff' if outline else None)
            cl = ' class="edge-label"' if outline else ''
            svg.append(f'<text x="{x}" y="{y + size}" font-size="{size}" font-weight="{600 if bold else 400}" text-anchor="{anchor}" fill="{fill}"{cl}>{html.escape(s)}</text>')

        rect(28, 28, 1624, 144, '#142c47', r=22)
        rect(56, 60, 6, 78, '#39c6ae', r=2)
        text(82, 48, self.title, 38, '#ffffff', True)
        text(82, 110, self.subtitle, 20, '#d0e0ef')
        text(1618, 54, 'STAYORA / 2026.11', 15, '#a8c3db', anchor='end')
        # Panel headings and surfaces.
        for p in self.panels:
            rect(28, p['y'], 1624, p['h'], '#ffffff', '#dce5ee', 20)
            rect(50, p['y']+20, 48, 34, '#eaf3fb', r=8)
            text(74, p['y']+25, p['number'], 18, '#37669a', True, 'middle')
            text(112, p['y']+21, p['title'], 26, INK, True)
            text(1616, p['y']+28, p['service'], 16, MUTED, anchor='end')

        # Paths are behind nodes. Manual orthogonal routing avoids crossings through boxes.
        for e in self.edges:
            pts = e['points']
            sp = [(round(x*scale), round(y*scale)) for x,y in pts]
            if e['dashed']:
                for (x0,y0),(x1,y1) in zip(sp, sp[1:]):
                    length = math.hypot(x1-x0, y1-y0)
                    if not length:
                        continue
                    for start in range(0, round(length), round(13*scale)):
                        end = min(start+7*scale, length)
                        d.line([(x0+(x1-x0)*start/length, y0+(y1-y0)*start/length),
                                (x0+(x1-x0)*end/length, y0+(y1-y0)*end/length)], fill=e['color'], width=3)
            else:
                d.line(sp, fill=e['color'], width=3, joint='curve')
            end, prev = pts[-1], pts[-2]
            ang = math.atan2(end[1]-prev[1], end[0]-prev[0])
            tri = [end, (end[0]-11*math.cos(ang)+5*math.sin(ang), end[1]-11*math.sin(ang)-5*math.cos(ang)),
                   (end[0]-11*math.cos(ang)-5*math.sin(ang), end[1]-11*math.sin(ang)+5*math.cos(ang))]
            d.polygon([(round(x*scale),round(y*scale)) for x,y in tri], fill=e['color'])
            path = 'M ' + ' L '.join(f'{x},{y}' for x,y in pts)
            dash = ' stroke-dasharray="8 6"' if e['dashed'] else ''
            svg.append(f'<path d="{path}" fill="none" stroke="{e["color"]}" stroke-width="2" stroke-linejoin="round"{dash}/><polygon points="' + ' '.join(f'{x:.2f},{y:.2f}' for x,y in tri) + f'" fill="{e["color"]}"/>')

        for n in self.nodes:
            x,y,w,h = (n[k] for k in ('x','y','w','h'))
            fill, accent = COLORS[n['color']]
            svg.append(f'<g class="node" data-key="{n["key"]}" role="button" tabindex="0" aria-label="{html.escape(n["title"], quote=True)}"><title>{html.escape(n["detail"])}</title>')
            svg.append(f'<rect class="node-box" x="{x}" y="{y}" width="{w}" height="{h}" rx="13" fill="{fill}" stroke="#d6e2ec"/>')
            d.rounded_rectangle([round(x*scale),round(y*scale),round((x+w)*scale),round((y+h)*scale)], radius=round(13*scale), fill=fill, outline='#d6e2ec', width=2)
            # A short colored bar makes the category legible without tinted outlines.
            rect(x+18, y+18, 4, 19, accent, r=2)
            ty = y+13
            if n['service']:
                text(x+32, ty, n['service'], 13, accent, True)
                ty += 26
            else:
                ty += 3
            for line in wrap(n['title'], w-40, 23, True):
                text(x+20, ty, line, 23, accent, True)
                ty += 31
            ty += 5
            for line in wrap(n['body'], w-40, 19):
                text(x+20, ty, line, 19, MUTED)
                ty += 27
            self.geometry_checks.append(dict(key=n['key'], bottom=ty, limit=y+h-7))
            assert ty <= y+h-7, f'Text overflows {self.key}/{n["key"]}: {ty}>{y+h-7}'
            assert x >= 28 and x+w <= W-28 and y+h < self.height-40
            svg.append('</g>')

        for e in self.edges:
            if e['label']:
                assert e['lx'] is not None and e['ly'] is not None
                text(e['lx'], e['ly'], e['label'], 17, e['color'], anchor='middle', outline=True)
        for n in self.notes:
            fill,accent = COLORS[n['color']]
            lines = wrap(n['text'], n['w']-32, n['size'])
            rect(n['x'], n['y'], n['w'], len(lines)*27+20, fill, r=9)
            for j,line in enumerate(lines):
                text(n['x']+16, n['y']+9+j*27, line, n['size'], accent)
        text(42, self.height-35, '依据：项目方案.txt + Stayora-execution-plan.md｜规则整理：2026-11-28', 15, MUTED)
        text(1638, self.height-35, '实线：业务流转  ·  虚线：事件 / 巡检', 15, MUTED, anchor='end')
        svg.append('</svg>')
        xml = '\n'.join(svg)
        ET.fromstring(xml)
        (ROOT / f'{self.key}.svg').write_text(xml, encoding='utf-8')
        im.save(ROOT / f'{self.key}.png', optimize=True)
        return xml


def overview():
    f = Figure('01-overview', 'Stayora · 项目业务总流程', '以预订闭环为主线，展示支付、退款、营销和异常补偿的关系', 2530)
    xs = [60,460,860,1260]
    f.panel(200, 310, '01', '角色、酒店检索与可用日历', 'user-service · hotel-service')
    specs = [
        ('o-auth','登录与角色校验','普通用户：查房、预订、取消\n运营：维护主数据、确认离店','USER / OPERATOR','blue'),
        ('o-search','搜索附近酒店','ES：名称、标签与地理距离\nMySQL 主数据维护搜索投影','HOTEL-SERVICE','blue'),
        ('o-calendar','查询日历快照','Caffeine → Redis 缓存 → 回源\n只展示可用数及快照时间','HOTEL-SERVICE','blue'),
        ('o-input','选房型、日期并提交','用户选房型，系统分配房间\n携带幂等键，可选一张券','USER → RESERVE','blue'),
    ]
    for x,(k,t,b,s,c) in zip(xs,specs): f.node(k,x,282,360,140,t,b,s,c)
    for x in xs[:-1]: f.edge([(x+360,352),(x+400,352)])
    f.note(60,445,1560,'查询可短暂降级到有效缓存快照；日历显示有房不构成预订承诺，实际占用必须经过下单校验。')
    f.panel(550, 310, '02', '预占物理房间与正式建单', 'reserve-service · Redis state · MySQL')
    specs = [
        ('o-admit','限流与幂等登记','Sentinel 拦截突刺流量\n同用户 + 请求号只执行一次','ADMISSION','teal'),
        ('o-room','选择候选物理房间','整个入住区间使用同一间房\n每次尝试先登记独立 token','ROOM ALLOCATION','teal'),
        ('o-lua','Lua 原子预占','校验所有日期片段的区间冲突\n全部无冲突才写入房态 Redis','REDIS STATE','teal'),
        ('o-commit','MySQL 正式提交','锁房间保护行，复查重叠\n同事务建单、占用、锁券、事件','RESERVE TRANSACTION','teal'),
    ]
    for x,(k,t,b,s,c) in zip(xs,specs): f.node(k,x,632,360,140,t,b,s,c)
    for x in xs[:-1]: f.edge([(x+360,702),(x+400,702)],color='#168775')
    f.edge([(1620,352),(1640,352),(1640,530),(44,530),(44,702),(60,702)],'提交预订',lx=840,ly=510)
    f.note(60,795,1560,'明确冲突可换候选房；明确回滚才精确释放 token；提交结果未知先查询，不能因超时直接释放已成功订单的占用。','teal')
    f.panel(900, 670, '03', '支付、取消、超时与离店结算', 'reserve-service · pay-service')
    f.node('o-pending',620,980,440,142,'待支付：创建模拟支付单','支付单按订单唯一；30 分钟支付期\n回调验签、金额校验、流水幂等','ORDER LIFECYCLE','blue','正式建单后进入 PENDING_PAYMENT，支付期限另算 30 分钟。用户发起模拟支付，支付单按订单号唯一。回调验签并校验订单、实付金额与币种，支付事实持久化；支付、取消和超时关单竞争同一订单状态。')
    f.edge([(1620,702),(1640,702),(1640,880),(840,880),(840,980)],color='#168775')
    f.node('o-paid',70,1185,460,142,'有效支付 → PAID','记录唯一有效扣款引用\n同事务核销锁定优惠券','PAYMENT ACCEPTED','blue', '有效支付须在订单锁内确认仍未到期。支付与超时竞争以数据库时间和订单状态为准，支付事实与订单状态分开持久化。')
    f.node('o-cancel',610,1185,460,142,'未支付取消 → CANCELLED','撤销数据库占用，返券或过期\n事件释放 Redis、关闭支付单','USER CANCEL','orange')
    f.node('o-timeout',1150,1185,460,142,'到期未付 → CLOSED_TIMEOUT','延迟消息 + 定时扫描兜底\n撤销占用、返券或过期、关支付单','30 MINUTES','orange')
    f.edge([(840,1122),(840,1148),(300,1148),(300,1185)],'未到期有效支付',color='#3b68b1',lx=480,ly=1124)
    f.edge([(840,1122),(840,1185)],'用户取消',color='#b97520',lx=915,ly=1138)
    f.edge([(840,1122),(840,1148),(1380,1148),(1380,1185)],'到达支付截止时间',color='#b97520',lx=1220,ly=1124)
    f.node('o-paid-cancel',70,1400,460,142,'已支付，入住前自助取消','转 CANCELLED；全额退款\n返券或过期，并撤销待生效奖品','REVERSE FLOW','orange')
    f.node('o-complete',610,1400,460,142,'到退房时间，运营确认离店','转 COMPLETED，结束有效占用\n支付侧校验后唯一创建模拟结算','COMPLETION','teal')
    f.node('o-late',1150,1400,460,142,'迟到或额外扣款 → 退款','取消、超时终态继续保持\n按实际扣款流水补偿退款一次','PAYMENT COMPENSATION','red')
    f.edge([(300,1327),(300,1400)],'入住前取消',color='#b97520',lx=387,ly=1350)
    f.edge([(530,1256),(560,1256),(560,1365),(840,1365),(840,1400)],'正常离店',color='#168775',lx=700,ly=1339)
    f.edge([(1380,1327),(1380,1400)],'到期后确认真实扣款',color='#bb5c4e',dashed=True,lx=1457,ly=1350)
    f.panel(1610, 300, '04', '支付触发抽奖，离店后奖励生效', 'marketing-service')
    specs = [
        ('o-eligible','有效支付事件建立资格','ORDER_PAID 幂等消费\n用户主动发起抽奖','ELIGIBILITY','purple'),
        ('o-draw','唯一抽奖尝试','订单号 + 活动号唯一\n固化候选奖品和预扣 token','DRAW ATTEMPT','purple'),
        ('o-prize','奖品库存与结果落库','Lua 预扣 + DB 条件扣减\n中奖、未中奖均只保存一个结果','PRIZE INVENTORY','purple'),
        ('o-reward','中奖权益先待生效','订单完成后生效\n订单取消则撤销并回补库存','REWARD LIFECYCLE','purple'),
    ]
    for x,(k,t,b,s,c) in zip(xs,specs): f.node(k,x,1692,360,140,t,b,s,c)
    for x in xs[:-1]: f.edge([(x+360,1762),(x+400,1762)],color='#7554b0')
    f.edge([(70,1256),(44,1256),(44,1684),(240,1684),(240,1692)],'ORDER_PAID',color='#7554b0',dashed=True,lx=240,ly=1662)
    f.note(60,1855,1560,'优惠券：营销侧管理模板与发券；预订侧管理用户券。锁券、支付核销、取消返券都跟随订单本地事务。','purple')
    f.panel(1950, 295, '05', '可靠消息与巡检补偿', '各数据所有者执行修复 · task-service 调度')
    specs = [
        ('o-outbox','业务事务 + Outbox','订单、支付等变更与事件同提交\n投递失败保留事件，退避补发','RELIABLE EVENTS','teal'),
        ('o-mq','RocketMQ 至少一次投递','建单 / 支付 / 取消 / 完成事件\n重复与乱序均为正常边界','EVENT DELIVERY','teal'),
        ('o-consume','消费幂等与业务唯一键','消费记录与本地变更同事务\n提交成功后确认消息','IDEMPOTENT CONSUMER','teal'),
        ('o-reconcile','定时核对业务结果','房态、资金、奖品库存对账\n可修复则补偿；失败告警可重放','TASK-SERVICE','teal'),
    ]
    for x,(k,t,b,s,c) in zip(xs,specs): f.node(k,x,2032,360,140,t,b,s,c)
    for x in xs[:-1]: f.edge([(x+360,2102),(x+400,2102)],color='#168775',dashed=True)
    f.note(60,2194,1560,'MySQL 保存正式订单与有效占用；Redis state 承担预占。Redis 丢数据先受控重建，巡检不能凭 token 到期误删有效占用。','teal')
    f.panel(2285, 170, '06', '运营与数据维护支撑', '并行支撑流程')
    f.note(60,2360,500,'主数据变更 → Outbox\n同步房间目录与 ES 搜索投影','blue',17)
    f.note(590,2360,500,'订单 / 房态变更 → 视图版本推进\n清理日历快照，再读取最新结果','blue',17)
    f.note(1120,2360,500,'终态 + 资金处理终结 + 补偿清空\n超出保留期后事务归档，仍可回查','blue',17)
    return f


def booking():
    f = Figure('02-booking', 'Stayora · 下单与并发一致性', '请求幂等在前，Lua 快速预占；MySQL 持久化占用构成最终确认', 1910)
    f.panel(200,1610,'01','预订提交路径与失败分支','reserve-service')
    cx, cw = 610, 460
    f.node('b-validate',cx,282,cw,142,'校验身份、参数与预订边界','用户来自 JWT；价格由服务端计算\n日期转酒店时区精确区间','VALIDATION','blue','身份取自 JWT。按酒店时区把入住、退房日期转为精确时间，校验最少提前 30 分钟、入住日最晚 D+90 和最长 14 晚。金额使用整数分，由服务端计算并保存价格、优惠、实付及币种快照。')
    f.node('b-request',cx,495,cw,142,'先登记幂等请求','唯一键：user_id + request_id\n保存摘要、状态与尝试期限','REQUEST REGISTRY','teal')
    f.node('b-existing',60,495,430,142,'已有相同请求号','同参返回原结果或 202 处理中\n异参返回 409，不再次抢房','IDEMPOTENCY','blue')
    f.node('b-candidate',cx,708,cw,142,'选择下一间候选物理房','一笔订单整个区间固定一间房\n先持久化 roomId 与 attempt token','CANDIDATE SELECTION','teal')
    f.node('b-lua',cx,921,cw,142,'Redis Lua：全片段校验后预占','对每个酒店日期分片检查重叠\n全部无冲突才写入，按 token 幂等','ATOMIC RESERVATION','teal')
    f.node('b-conflict',1190,921,430,142,'明确冲突 → 更换候选','Lua 未写入：直接试下一间\n全部候选明确不可用才判无房','RETRY NEXT ROOM','orange')
    f.node('b-db',cx,1134,cw,169,'MySQL RC 短事务复查','锁请求记录，再锁房间保护行\n校验房间启用、token 与时间\n当前读检查正式占用是否重叠','DATABASE GUARD','teal')
    f.node('b-dbconflict',1190,1134,430,169,'DB 检测到已有占用','精确释放当前候选 token\n继续尝试同房型的其他房间\n不得把一个房型的一间冲突当无房','PERSISTED OVERLAP','orange')
    f.node('b-commit',cx,1374,cw,169,'同事务持久化正式预订','待支付订单 + 有效占用 + 锁券\n幂等请求结果 + Outbox 事件\n整个事务成功后才形成正式订单','ATOMIC COMMIT','teal')
    f.node('b-rollback',60,1374,430,169,'明确回滚','将请求登记为失败\n按 token 精确释放预占\n不得误删其他尝试或订单占用','DEFINITE FAILURE','orange')
    f.node('b-unknown',1190,1374,430,169,'提交或预占结果未知','查原请求、订单或 token\n保持可查询的处理中状态\n由所有者巡检确认后补写或释放','UNCERTAIN RESULT','red')
    f.node('b-created',cx,1628,cw,142,'返回唯一订单与支付期限','新建 201；成功重放 200\n支付期限自正式建单起另算 30 分钟','CREATED','blue')
    for top,bottom in [(424,495),(637,708),(850,921),(1063,1134),(1303,1374),(1543,1628)]:
        f.edge([(840,top),(840,bottom)],color='#168775')
    f.edge([(610,566),(490,566)],'已存在',lx=550,ly=535)
    f.edge([(1070,992),(1190,992)],'明确冲突',color='#b97520',lx=1130,ly=959)
    f.edge([(1405,921),(1405,779),(1070,779)],'还有候选',color='#b97520',lx=1230,ly=748)
    f.edge([(1070,1218),(1190,1218)],'发现重叠',color='#b97520',lx=1130,ly=1185)
    f.edge([(1620,1218),(1637,1218),(1637,678),(840,678),(840,708)],'先释放原 token，再尝试',color='#b97520',lx=1380,ly=648)
    f.edge([(610,1458),(490,1458)],'明确失败',color='#b97520',lx=550,ly=1426)
    f.edge([(1070,1458),(1190,1458)],'结果未明',color='#bb5c4e',lx=1130,ly=1426)
    f.note(60,282,430,'区间采用 [checkIn, checkOut)\n重叠：oldStart < newEnd 且\noldEnd > newStart\n相邻退房与入住时刻不冲突。','blue')
    f.note(1190,282,430,'写 HTTP 禁用自动重试。\n网络超时先查原幂等键；\n用户可用原键恢复同一动作。','orange')
    f.note(60,735,430,'付款前锁券发生在房态预占之后。\n券的归属、有效期、适用范围\n及状态均在下单事务中校验。','purple')
    f.note(60,972,430,'尝试期限与支付期限相互独立。\n尝试超时不代表正式订单失效；\n巡检先确认数据库状态再释放。','red')
    f.note(1190,1640,430,'存在未明尝试或候选未检查完：\n返回处理中或依赖异常，\n不得包装为正常无房。','red')
    f.note(60,1828,1560,'核心不变量：同一用户幂等键最多一单；同一物理房间无有效重叠占用；同一用户券最多被一笔订单锁定。','teal')
    return f


def lifecycle():
    f = Figure('03-lifecycle', 'Stayora · 订单状态与资金流转', '订单、扣款、退款与结算分别持久化；订单终态不会被迟到支付重新打开', 1690)
    f.panel(200,1330,'01','状态迁移、有效条件与逆向处理','reserve-service · pay-service')
    f.node('s-pending',610,295,460,142,'PENDING_PAYMENT · 待支付','正式建单后 30 分钟到期\n取消、支付与关单按订单状态串行','ORDER STATE','blue')
    f.node('s-timeout',1180,295,430,142,'CLOSED_TIMEOUT · 超时关闭','到期扫描 / 延迟消息触发\n释放 DB 占用、券及后续 Redis 占用','TERMINAL STATE','orange')
    f.node('s-cancel',60,650,430,169,'CANCELLED · 已取消','未支付时用户可取消\n已支付仅计划入住前可自助取消\n返券或过期、关闭支付单与释放房态','TERMINAL STATE','orange')
    f.node('s-paid',610,650,460,169,'PAID · 已支付','仅接纳一条未到期有效扣款\n同事务保存凭据并核销优惠券\n付款后不立即结算','ORDER STATE','blue')
    f.node('s-late',1180,650,430,169,'终态收到真实扣款','取消 / 超时后确认迟到扣款\n保持订单终态，登记退款指令\n额外异常扣款按原流水处理','LATE / EXTRA CHARGE','red')
    f.node('s-refund',60,1020,430,169,'退款处理','已有有效扣款才全额退款\n稳定退款号关联原扣款流水\n回调丢失时主动查询，保证一次退款','REFUND','orange')
    f.node('s-complete',610,1020,460,169,'COMPLETED · 已完成','到 check_out_at 后运营确认离店\n撤销有效占用、记录完成事件\n没有独立的“入住登记”状态','TERMINAL STATE','teal')
    f.node('s-compensate',1180,1020,430,169,'补偿退款','每条真实扣款独立核实\n相同流水重放不会重复退款\n已完成订单额外扣款由对账处理','COMPENSATION','red')
    f.node('s-settle',610,1330,460,142,'唯一模拟结算','校验完成、有效收款与退款状态\n按订单号唯一创建结算记录','SIMULATED SETTLEMENT','teal')
    f.edge([(840,437),(840,650)],'未到期收到有效支付事实',color='#3b68b1',lx=840,ly=528)
    f.edge([(1070,366),(1180,366)],'到期',color='#b97520',lx=1125,ly=331)
    f.edge([(610,366),(275,366),(275,650)],'未支付，用户取消',color='#b97520',lx=432,ly=336)
    f.edge([(610,735),(490,735)],'入住前取消',color='#b97520',lx=550,ly=703)
    f.edge([(275,819),(275,1020)],'若已发生有效扣款',color='#b97520',lx=275,ly=905)
    f.edge([(840,819),(840,1020)],'到退房时间 + 运营确认',color='#168775',lx=840,ly=905)
    f.edge([(840,1189),(840,1330)],'ORDER_COMPLETED',color='#168775',dashed=True,lx=840,ly=1242)
    f.edge([(1395,437),(1395,650)],'关闭后确认真实扣款',color='#bb5c4e',dashed=True,lx=1395,ly=528)
    f.edge([(1395,819),(1395,1020)],'按扣款流水补偿',color='#bb5c4e',dashed=True,lx=1395,ly=905)
    f.note(60,1308,430,'没有扣款时无需退款。\n取消响应可先返回退款待处理，\n资金终态由退款结果确认。','orange')
    f.note(1180,1308,430,'回调先验签与金额 / 币种。\n重复消息返回原结果；\n已接纳扣款不因旧消息被覆盖。','red')
    f.note(60,1547,1560,'优惠券：AVAILABLE → LOCKED（建单）→ USED（支付）；取消时按原有效期返为 AVAILABLE 或转 EXPIRED，均校验所属订单。','purple')
    return f


def reliability():
    f = Figure('04-marketing-recovery', 'Stayora · 营销联动与后台补偿', '唯一业务结果贯穿抽奖、消息消费、资金对账、房态恢复与历史归档', 1940)
    f.panel(200,830,'01','付款后可抽奖，完成后权益生效','marketing-service')
    f.node('m-eligible',60,295,460,142,'有效支付事件建立抽奖资格','消费者检查订单版本与终态\n已取消的订单不会因旧支付恢复资格','ORDER_PAID','purple')
    f.node('m-attempt',610,295,460,142,'先登记唯一抽奖尝试','唯一键：order_no + activity_id\n固化候选奖品与预扣 token','DRAW REQUEST','purple')
    f.node('m-stock',1160,295,460,142,'预扣与库存落库','Redis Lua 预扣 + DB 条件扣减\n同事务提交库存和抽奖结果','PRIZE INVENTORY','purple')
    f.node('m-result',1160,540,460,142,'保存唯一抽奖结果','中奖与未中奖均持久化为终态\n重复提交返回同一次结果','DURABLE RESULT','purple')
    f.node('m-pending',610,540,460,142,'中奖：权益待生效','与所属订单的状态联动\n取消与完成处理按营销订单串行','PENDING REWARD','purple')
    f.node('m-no-win',60,540,460,142,'未中奖：保存最终结果','相同订单和活动不会再次抽取\n依赖恢复也不会更换候选奖品','NO WIN','plain')
    f.node('m-active',350,790,460,142,'完成订单 → 权益生效','ORDER_COMPLETED 幂等推进\n相同事件不会重复发奖','ACTIVATE','teal')
    f.node('m-revoke',900,790,460,142,'取消订单 → 撤销待生效权益','记录库存回补事件\n权益最终不可用，库存收敛一致','REVOKE','orange')
    f.edge([(520,366),(610,366)],color='#7554b0')
    f.edge([(1070,366),(1160,366)],color='#7554b0')
    f.edge([(1390,437),(1390,540)],color='#7554b0')
    f.edge([(1160,611),(1070,611)],'中奖',color='#7554b0',lx=1115,ly=578)
    f.edge([(1250,540),(1250,488),(290,488),(290,540)],'未中奖',lx=770,ly=460)
    f.edge([(745,682),(745,730),(580,730),(580,790)],'ORDER_COMPLETED',color='#168775',dashed=True,lx=560,ly=701)
    f.edge([(935,682),(935,730),(1130,730),(1130,790)],'ORDER_CANCELLED',color='#b97520',dashed=True,lx=1130,ly=701)
    f.note(60,956,1560,'明确回滚才释放预扣 token；提交结果未知先查抽奖记录。恢复沿用原候选奖品；库存重建期间暂停抽奖写入。','purple')
    f.panel(1070,760,'02','可靠投递、巡检与数据维护','task-service 调度，数据所有者执行事务和修复')
    xs=[60,460,860,1260]
    specs=[
        ('r-outbox','本地事务写 Outbox','事件与业务一起提交\n租约领取，原事件 ID 退避重发','PRODUCER'),
        ('r-mq','RocketMQ 投递','允许重复、乱序、延迟\n发送成功不等于业务已生效','BROKER'),
        ('r-inbox','消费者幂等处理','消费记录 + 本地变更同事务\n外部退款另交幂等执行器','CONSUMER'),
        ('r-task','核验预期业务结果','巡检缺失或不一致结果\n补偿、告警、原事件人工重放','TASK-SERVICE'),
    ]
    for x,(k,t,b,s) in zip(xs,specs): f.node(k,x,1155,360,142,t,b,s,'teal')
    for x in xs[:-1]: f.edge([(x+360,1226),(x+400,1226)],color='#168775',dashed=True)
    specs=[
        ('r-rooms','房态与请求对账','失败残片：确认后释放\n有效占用缺失：补写或受控重建\n不凭尝试超时删除有效订单','ROOMS'),
        ('r-funds','订单与资金对账','核对订单、支付、机构流水\n迟到 / 额外扣款：补偿退款\n已完成未结算：核实后补齐','FUNDS'),
        ('r-marketing','营销与库存对账','核对资格、结果与库存账本\n补发缺失效果、回补取消奖品\n锁定券跟随订单处理','MARKETING'),
        ('r-archive','历史归档与回查','终态且退款 / 结算处理终结\n无待补偿、区间已结束\n归档后仍处理迟到扣款','ARCHIVE'),
    ]
    for x,(k,t,b,s) in zip(xs,specs): f.node(k,x,1440,360,175,t,b,s,'blue')
    f.edge([(1440,1297),(1440,1375),(240,1375),(240,1440)],color='#71869c',dashed=True)
    for x in xs[1:]: f.edge([(x+180,1375),(x+180,1440)],color='#71869c',dashed=True)
    f.note(60,1655,1560,'跨服务通过 HTTP / MQ 交互，任务中心不直接修改其他服务的业务表。达到重试上限后保留异常、告警并支持按业务键定位。','teal')
    f.note(60,1732,1560,'运营主数据 → Outbox → 房间目录 / ES 搜索投影；订单房态变更 → 日历版本推进与缓存失效。上述旁路均不替代下单最终校验。','blue')
    f.note(60,1855,1560,'设计范围：自营酒店、模拟支付 / 退款 / 结算、单房型自动选一间物理房；首期日期预订，无实际入住登记和入住后自助退款。','plain',17)
    return f


def drawio(figures):
    mx = ET.Element('mxfile', host='app.diagrams.net', agent='Stayora', version='24.7.17')
    names=['业务总流程','下单与并发一致性','订单状态与资金','营销与后台补偿']
    for f,name in zip(figures,names):
        diagram=ET.SubElement(mx,'diagram',id=f.key,name=name)
        model=ET.SubElement(diagram,'mxGraphModel',dx='1680',dy=str(f.height),grid='1',gridSize='10',guides='1',tooltips='1',connect='1',arrows='1',fold='1',page='1',pageScale='1',pageWidth='1680',pageHeight=str(f.height),math='0',shadow='0')
        root=ET.SubElement(model,'root')
        ET.SubElement(root,'mxCell',id='0');ET.SubElement(root,'mxCell',id='1',parent='0')
        counter=0
        def cell(value,x,y,w,h,style):
            nonlocal counter
            counter+=1
            c=ET.SubElement(root,'mxCell',id=f'v{counter}',value=value,style=style,vertex='1',parent='1')
            ET.SubElement(c,'mxGeometry',x=str(x),y=str(y),width=str(w),height=str(h),attrib={'as':'geometry'})
            return c
        cell(f.title,28,28,1624,144,'rounded=1;whiteSpace=wrap;html=0;fillColor=#142c47;strokeColor=none;fontColor=#ffffff;fontSize=34;fontStyle=1;fontFamily=Microsoft YaHei;align=left;spacingLeft=36;')
        for p in f.panels:
            cell('',28,p['y'],1624,p['h'],'rounded=1;fillColor=#ffffff;strokeColor=#dce5ee;')
            cell(p['number']+'  '+p['title'],50,p['y']+16,1540,44,'text;html=0;strokeColor=none;fillColor=none;align=left;fontSize=25;fontStyle=1;fontColor=#172e4a;fontFamily=Microsoft YaHei;')
        for e in f.edges:
            counter+=1
            c=ET.SubElement(root,'mxCell',id=f'e{counter}',value=e['label'],edge='1',parent='1',style=f'endArrow=block;endFill=1;strokeColor={e["color"]};strokeWidth=2;fontSize=17;fontFamily=Microsoft YaHei;labelBackgroundColor=#ffffff;'+('dashed=1;' if e['dashed'] else ''))
            g=ET.SubElement(c,'mxGeometry',relative='1',attrib={'as':'geometry'})
            ET.SubElement(g,'mxPoint',x=str(e['points'][0][0]),y=str(e['points'][0][1]),attrib={'as':'sourcePoint'})
            ET.SubElement(g,'mxPoint',x=str(e['points'][-1][0]),y=str(e['points'][-1][1]),attrib={'as':'targetPoint'})
            # Attach endpoints to editable nodes so moving a node preserves its links.
            for attr, point, prefix in [('source',e['points'][0],'exit'),('target',e['points'][-1],'entry')]:
                px,py=point
                for n in f.nodes:
                    nx,ny,nw,nh=(n[k] for k in ('x','y','w','h'))
                    on_x=(px==nx or px==nx+nw) and ny<=py<=ny+nh
                    on_y=(py==ny or py==ny+nh) and nx<=px<=nx+nw
                    if on_x or on_y:
                        c.set(attr,n['key'])
                        c.set('style',c.get('style')+f'{prefix}X={(px-nx)/nw:.6f};{prefix}Y={(py-ny)/nh:.6f};{prefix}Dx=0;{prefix}Dy=0;{prefix}Perimeter=0;')
                        break
            if len(e['points'])>2:
                a=ET.SubElement(g,'Array',attrib={'as':'points'})
                for x,y in e['points'][1:-1]: ET.SubElement(a,'mxPoint',x=str(x),y=str(y))
        for n in f.nodes:
            fill,accent=COLORS[n['color']]
            value=html.escape(n['service'])+'<br><b>'+html.escape(n['title'])+'</b><br>'+html.escape(n['body']).replace('\n','<br>')
            c=cell(value,n['x'],n['y'],n['w'],n['h'],f'rounded=1;whiteSpace=wrap;html=1;fillColor={fill};strokeColor=#d6e2ec;fontColor={accent};fontSize=20;fontFamily=Microsoft YaHei;align=left;verticalAlign=middle;spacing=18;')
            c.set('id',n['key'])
        for n in f.notes:
            fill,accent=COLORS[n['color']]
            h=len(wrap(n['text'],n['w']-32,n['size']))*27+20
            cell(n['text'],n['x'],n['y'],n['w'],h,f'rounded=1;whiteSpace=wrap;html=0;fillColor={fill};strokeColor=none;fontColor={accent};fontSize={n["size"]};fontFamily=Microsoft YaHei;align=left;spacing=12;')
    ET.indent(mx)
    ET.ElementTree(mx).write(ROOT/'stayora-flowcharts.drawio',encoding='utf-8',xml_declaration=True)


def viewer(figures, svgs):
    source=(ROOT/'viewer-template.html').read_text(encoding='utf-8')
    data={f.key:{'title':f.title,'nodes':{n['key']:n for n in f.nodes}} for f in figures}
    panels='\n'.join(f'<section class="figure-panel" id="{f.key}" role="tabpanel" aria-labelledby="tab-{f.key}"'+(' hidden' if i else '')+'>'+svg+'</section>' for i,(f,svg) in enumerate(zip(figures,svgs)))
    tabs=''.join(f'<button type="button" id="tab-{f.key}" role="tab" aria-selected="{str(i==0).lower()}" aria-controls="{f.key}" data-tab="{f.key}">{i+1:02d} '+t+'</button>' for i,(f,t) in enumerate(zip(figures,['业务总流程','下单与并发','订单与资金','营销与补偿'])))
    content=source.replace('<!--TABS-->',tabs).replace('<!--FIGURES-->',panels).replace('/*FIGURE_DATA*/',json.dumps(data,ensure_ascii=False).replace('</','<\\/'))
    (ROOT/'stayora-project-flowchart.html').write_text(content,encoding='utf-8')


def main():
    figures=[overview(),booking(),lifecycle(),reliability()]
    svgs=[f.render() for f in figures]
    drawio(figures)
    viewer(figures,svgs)
    audit={'figures':[{'id':f.key,'height':f.height,'nodes':len(f.nodes),'edges':len(f.edges),'text_fits':all(x['bottom']<=x['limit'] for x in f.geometry_checks)} for f in figures]}
    (ROOT/'layout-validation.json').write_text(json.dumps(audit,indent=2),encoding='utf-8')
    print(json.dumps(audit))


if __name__=='__main__':
    main()
