/* =====================================================================
   Helix Ink Core —— 笔迹几何单一源（2026-11-09 从 ink.js 抽离）
   本体（ink.js / app.js）与离线测试台、Pad 测试页共用这一份代码，
   修改几何只改这里，禁止在别处复制一份。
   纯函数层：不碰 DOM、不碰存储；依赖全局 clamp / dist（ink.js 提供，
   独立运行时由下方守卫补齐，实现与 ink.js 逐字一致）。
   ===================================================================== */
if (typeof clamp !== 'function') { globalThis.clamp = function (v, a, b) { return Math.min(b, Math.max(a, v)); }; }
if (typeof dist !== 'function') { globalThis.dist = function (x1, y1, x2, y2) { return Math.hypot(x2 - x1, y2 - y1); }; }

/* ---------- 笔迹几何：按 space-3 定版整形链复刻 ----------
   原始点列 → 弧长重采样（压感插值）→ 压感两遍三点平滑去量化 → 压缩曲线
   0.45+0.55·p^0.65 映射半径 → 中心线按半径缩放的位置调理（二项平均，笔越细越强）
   → Chaikin 切角 → 按弧长收尖（每端封顶总长 1/4，短笔画收尖下限上浮到 0.92、
   笔尖延伸随短度变短）→ 法线偏移 + 二次曲线穿点的矢量轮廓。 */
function resampleByArc(pts, step) {
  if (pts.length < 2) return pts.map(p => [p[0], p[1], p[2] == null ? 0.5 : p[2]]);
  const out = [[pts[0][0], pts[0][1], pts[0][2] == null ? 0.5 : pts[0][2]]];
  let prev = pts[0], carry = 0;
  for (let i = 1; i < pts.length; i++) {
    let cur = pts[i];
    let segLen = dist(prev[0], prev[1], cur[0], cur[1]);
    let cx = prev[0], cy = prev[1], cp = prev[2] == null ? 0.5 : prev[2];
    while (carry + segLen >= step && segLen > 0) {
      const need = step - carry;
      const t = need / segLen;
      cx = cx + (cur[0] - cx) * t; cy = cy + (cur[1] - cy) * t;
      cp = cp + ((cur[2] == null ? 0.5 : cur[2]) - cp) * t;
      out.push([cx, cy, cp]);
      segLen = dist(cx, cy, cur[0], cur[1]);
      carry = 0;
    }
    carry += segLen;
    prev = cur;
  }
  const last = pts[pts.length - 1];
  const lp = out[out.length - 1];
  if (dist(lp[0], lp[1], last[0], last[1]) > 0.4) out.push([last[0], last[1], last[2] == null ? 0.5 : last[2]]);
  return out;
}
/* 向心 Catmull-Rom 样条重构：原始采样点稀疏时（写得快、或视图比例小——
   一屏距对应很多页单位），点间直线弦会把手势的曲率切掉，后续的局部调理
   窗口太小补不回来。先用过点样条把曲线本身重建出来再采样，后面的
   重采样/调理/Chaikin 只做局部抛光。向心参数化避免普通 CR 的过冲与自交。 */
function crSegment(p0, p1, p2, p3, k, out) {
  const d = (a, b) => Math.max(Math.hypot(b[0] - a[0], b[1] - a[1]), 1e-3);
  const t0 = 0, t1 = Math.sqrt(d(p0, p1)), t2 = t1 + Math.sqrt(d(p1, p2)), t3 = t2 + Math.sqrt(d(p2, p3));
  for (let j = 1; j <= k; j++) {
    const t = t1 + (t2 - t1) * (j / k);
    const a1x = (t1 - t) / (t1 - t0) * p0[0] + (t - t0) / (t1 - t0) * p1[0];
    const a1y = (t1 - t) / (t1 - t0) * p0[1] + (t - t0) / (t1 - t0) * p1[1];
    const a2x = (t2 - t) / (t2 - t1) * p1[0] + (t - t1) / (t2 - t1) * p2[0];
    const a2y = (t2 - t) / (t2 - t1) * p1[1] + (t - t1) / (t2 - t1) * p2[1];
    const a3x = (t3 - t) / (t3 - t2) * p2[0] + (t - t2) / (t3 - t2) * p3[0];
    const a3y = (t3 - t) / (t3 - t2) * p2[1] + (t - t2) / (t3 - t2) * p3[1];
    const b1x = (t2 - t) / (t2 - t0) * a1x + (t - t0) / (t2 - t0) * a2x;
    const b1y = (t2 - t) / (t2 - t0) * a1y + (t - t0) / (t2 - t0) * a2y;
    const b2x = (t3 - t) / (t3 - t1) * a2x + (t - t1) / (t3 - t1) * a3x;
    const b2y = (t3 - t) / (t3 - t1) * a2y + (t - t1) / (t3 - t1) * a3y;
    const cx = (t2 - t) / (t2 - t1) * b1x + (t - t1) / (t2 - t1) * b2x;
    const cy = (t2 - t) / (t2 - t1) * b1y + (t - t1) / (t2 - t1) * b2y;
    const cp = p1[2] + (p2[2] - p1[2]) * (j / k);
    out.push([cx, cy, cp]);
  }
}
function splineSample(pts, step) {
  if (!pts || pts.length < 3) return pts;
  const norm = pts.map(p => [p[0], p[1], p[2] == null ? 0.5 : p[2]]);
  const dd = [norm[0]];
  for (let i = 1; i < norm.length; i++) {
    const l = dd[dd.length - 1];
    if (Math.hypot(norm[i][0] - l[0], norm[i][1] - l[1]) >= 0.8) dd.push(norm[i]);
  }
  if (dd.length < 3) return dd;
  const n = dd.length;
  const out = [dd[0]];
  // 端点就用端点本身作外侧控制点：实测镜像外推反而会把首尾段的切线往内拉、
  // 塌陷更深；重复端点的塌陷最小，且首尾段正好在收尖最细处，不显眼
  for (let i = 0; i < n - 1; i++) {
    const p0 = dd[Math.max(0, i - 1)], p1 = dd[i], p2 = dd[i + 1], p3 = dd[Math.min(n - 1, i + 2)];
    const chord = Math.hypot(p2[0] - p1[0], p2[1] - p1[1]);
    const k = Math.max(1, Math.ceil(chord / step));
    crSegment(p0, p1, p2, p3, k, out);
  }
  return out;
}
function shadeColor(hex, k) {
  if (!k || k === 1 || !hex || hex[0] !== '#' || hex.length < 7) return hex;
  const c = [1, 3, 5].map(i => parseInt(hex.substr(i, 2), 16));
  if (c.some(isNaN)) return hex;
  const t = Math.min(Math.abs(k - 1), 0.85);
  const target = k < 1 ? 255 : 0;
  return '#' + c.map(v => Math.round(v + (target - v) * t).toString(16).padStart(2, '0')).join('');
}
function buildStrokeGeometry(stroke, opts) {
  const finalMode = !opts || opts.final !== false;
  const raw = stroke.pts;
  if (!raw || raw.length === 0) return null;
  const half = stroke.width / 2;
  const step = clamp(stroke.width * 0.45, 1.0, 4.5);
  // 笔感参数（v0.35.0）：pf 随笔迹存（落笔时快照），旧笔迹无 pf 走默认=旧行为
  const pf = stroke.pf || {};
  const gam = pf.g || 1, stab = pf.s == null ? 1 : pf.s, sharp = pf.sh || 0;
  const prMin = pf.v===2 ? 1-.9*clamp(pf.pr,0,1) : pf.pr == null ? 0.30 : (0.96 - 0.86 * clamp(pf.pr, 0, 1));
  const prSpan = 1 - prMin;
  const pCurve = p => gam === 1 ? p : Math.pow(p, 1 / gam);
  /* 高稳定性前置平滑（v0.38.0）：stab>1 时先在原始点列上做保角平滑再拟样条。
     样条会忠实跟随逐点抖动、成型后调理压不住高频噪声，这是 v0.35–0.37 稳定性
     参数手感不明显的根因。转角大（折笔）处 w→0 不平滑；stab<=1 路径逐字不变。 */
  let rawPts = raw;
  if (stab > 1 && raw.length >= 4) {
    rawPts = raw.map(p => [p[0], p[1], p[2]]);
    const ex = Math.min(3, Math.round((stab - 1) * 1.5));
    for (let pass = 0; pass < ex; pass++) {
      const srcp = rawPts.map(p => [p[0], p[1], p[2]]);
      for (let i = 1; i < rawPts.length - 1; i++) {
        const ax = srcp[i][0] - srcp[i - 1][0], ay = srcp[i][1] - srcp[i - 1][1];
        const bx = srcp[i + 1][0] - srcp[i][0], by = srcp[i + 1][1] - srcp[i][1];
        const la = Math.hypot(ax, ay) || 1, lb = Math.hypot(bx, by) || 1;
        const bendA = Math.acos(clamp((ax * bx + ay * by) / (la * lb), -1, 1));
        const w = 0.25 * (0.35 + 0.65 * clamp(1 - bendA / 0.7, 0, 1)); // 逐点交替抖动的段间角也很大，纯硬保护会把抖动当折笔放过；保留 35% 底量
        if (w > 0.01) rawPts[i] = [srcp[i][0] + (srcp[i - 1][0] + srcp[i + 1][0] - 2 * srcp[i][0]) * w,
                                   srcp[i][1] + (srcp[i - 1][1] + srcp[i + 1][1] - 2 * srcp[i][1]) * w, srcp[i][2]];
      }
    }
  }
  /* stab=0 原始保真（v0.61.0，Wind 定优先降稳定度）：样条重构+等距重采样
     与下面的 Chaikin 切角是两道不随滑杆关闭的平滑——快速小幅连笔的折返
     被它们抹成圆弧（写成弯曲的直线）。stab=0 时中心线直接用原始采样折线
     （仅去掉 0.35 内的近重复点、末点必留），每个真实转折都保留；
     stab>=1 路径逐字不变。 */
  let pts;
  if (stab <= 0) {
    pts = [];
    for (const p of rawPts) {
      const q = pts[pts.length - 1];
      if (!q || dist(q[0], q[1], p[0], p[1]) >= 0.35) pts.push([p[0], p[1], p[2] == null ? 0.5 : p[2]]);
    }
    const lp = rawPts[rawPts.length - 1];
    const q = pts[pts.length - 1];
    if (q && (q[0] !== lp[0] || q[1] !== lp[1])) pts.push([lp[0], lp[1], lp[2] == null ? 0.5 : lp[2]]);
    if (!pts.length) pts = [[raw[0][0], raw[0][1], raw[0][2] == null ? 0.5 : raw[0][2]]];
  } else {
    pts = resampleByArc(splineSample(rawPts, step), step);
  }
  if (pts.length === 1 && raw.length >= 2) {
    // 落笔圆点守卫：原始点≥2 却被重采样压成 1 点时不许走单点圆分支——否则
    // 书写首帧是满半径圆点、下一帧切换路径起笔收尖，同点半径塌陷成闪烁
    // （Wind 2026-11-03）。用首末原始点顶成两点几何，走正常管线。
    const a = raw[0], b = raw[raw.length - 1];
    pts = (a[0] === b[0] && a[1] === b[1])
      ? [[a[0], a[1], a[2]], [a[0] + 0.01, a[1], b[2]]]
      : [[a[0], a[1], a[2]], [b[0], b[1], b[2]]];
  }
  const n = pts.length;
  if (n === 1) {
    const p = pCurve(clamp(raw[0][2] == null ? 0.5 : raw[0][2], 0, 1));
    const r = stroke.tool === 'highlighter' ? half : pf.v===2 ? half*(prMin+prSpan*p) : Math.max(half * (0.30 + 0.70 * Math.pow(p, 0.8)), 0.8);
    return { pts: [[pts[0][0], pts[0][1]]], radii: [r], cum: [0], single: true };
  }
  // 压感两遍三点平滑
  let pr = pts.map(p => pCurve(clamp(p[2], 0, 1)));
  /* 压感去噪（v0.23.0 加宽）：压感采样噪声直接变成半径噪声、双边同相位
     抖动——997% 下看就是边缘毛糙。原 [1,2,1] 两遍太窄；改五点高斯核
     [1,2,3,2,1] 两遍 + [1,2,1] 一遍，端点钉住不平滑（起笔/收笔真实压感）。 */
  if (stab > 0) {
  const K5 = [1, 2, 3, 2, 1];
  for (let pass = 0; pass < 2; pass++) {
    const q = pr.slice();
    for (let i = 1; i < n - 1; i++) {
      let acc = 0, wsum = 0;
      for (let k = -2; k <= 2; k++) { const j = Math.min(n - 1, Math.max(0, i + k)); const w = K5[k + 2]; acc += pr[j] * w; wsum += w; }
      q[i] = acc / wsum;
    }
    pr = q;
  }
  { const q = pr.slice(); for (let i = 1; i < n - 1; i++) q[i] = (pr[i - 1] + 2 * pr[i] + pr[i + 1]) / 4; pr = q; }
  if (stab > 1) { const ex = Math.round((stab - 1) * 2); for (let pass = 0; pass < ex; pass++) { const q = pr.slice(); for (let i = 1; i < n - 1; i++) q[i] = (pr[i - 1] + 2 * pr[i] + pr[i + 1]) / 4; pr = q; } }
  }
  let radii = pr.map(p => stroke.tool === 'highlighter' ? half : half * (prMin + prSpan * (pf.v===2?p:Math.pow(p, 0.8))));
  // 中心线位置调理：二项平均，强度按平均半径缩放（笔越细越强）
  const avgR = radii.reduce((a, b) => a + b, 0) / n;
  const strength = stroke.tool === 'highlighter' ? 0.3 : clamp((1.35 - avgR * 0.30) * stab, 0, 1);
  if (strength > 0.02) {
    const passes = strength > 0.55 ? 2 + (stab > 1 ? Math.round((stab - 1) * 4) : 0) : 1; // stab>1 增遍数：细笔时 strength 在 1 附近饱和，只靠强度滑杆上半段会失效
    /* 转角自适应（v0.23.0）：缓弯/直线处全强度去噪，急弯（汉字折笔）自动
       收力——否则大倍率下长曲线顺滑了，小字又被抹圆。转角只算一次。 */
    const bend = new Array(n).fill(0);
    for (let i = 1; i < n - 1; i++) {
      const ax = pts[i][0] - pts[i - 1][0], ay = pts[i][1] - pts[i - 1][1];
      const bx = pts[i + 1][0] - pts[i][0], by = pts[i + 1][1] - pts[i][1];
      const la = Math.hypot(ax, ay) || 1, lb = Math.hypot(bx, by) || 1;
      bend[i] = Math.acos(clamp((ax * bx + ay * by) / (la * lb), -1, 1));
    }
    for (let pass = 0; pass < passes; pass++) {
      const src = pts.map(p => [p[0], p[1], p[2]]);
      for (let i = 1; i < n - 1; i++) {
        const w = Math.min(0.6, 0.25 * strength * clamp(1 - bend[i] / 0.9, 0.05, 1) * (0.35 + 0.65 * stab)); // stab=1 时系数恰为 1，与旧版逐字一致
        pts[i][0] = src[i][0] + (src[i - 1][0] + src[i + 1][0] - 2 * src[i][0]) * w;
        pts[i][1] = src[i][1] + (src[i - 1][1] + src[i + 1][1] - 2 * src[i][1]) * w;
      }
    }
  }
  // Chaikin 切角一遍（半径线性插值）；stab=0 跳过——切角会把连笔的尖折返削圆
  if (n >= 3 && stab > 0) {
    const cp = [pts[0]], cr = [radii[0]];
    for (let i = 0; i < pts.length - 1; i++) {
      const a = pts[i], b = pts[i + 1];
      cp.push([a[0] * 0.75 + b[0] * 0.25, a[1] * 0.75 + b[1] * 0.25, 0]);
      cp.push([a[0] * 0.25 + b[0] * 0.75, a[1] * 0.25 + b[1] * 0.75, 0]);
      cr.push(radii[i] * 0.75 + radii[i + 1] * 0.25, radii[i] * 0.25 + radii[i + 1] * 0.75);
    }
    cp.push(pts[pts.length - 1]); cr.push(radii[radii.length - 1]);
    pts = cp; radii = cr;
  }
  const c = pts.map(p => [p[0], p[1]]);
  const m = c.length;
  const cum = [0];
  for (let i = 1; i < m; i++) cum.push(cum[i - 1] + dist(c[i][0], c[i][1], c[i - 1][0], c[i - 1][1]));
  const total = cum[m - 1] || 1;
  if (stroke.tool === 'highlighter') return { pts: c, radii, cum };
  // 收尖只做起笔一侧（22 单位），live 与 final 完全同一套公式——这是两轮
  //   反馈后的定案：v0.22.2 前 final 给短笔画抬下限「补饱满」→ 落笔变粗；
  //   v0.22.2 只留收笔收尖 + 抬笔点压感钳到 0.12 → 落笔又变细（短笔画大半
  //   落在收尖区里）。所见即所得：落笔结算不再改任何半径，收笔的细尾交给
  //   抬笔点携带的真实压感淡出（见 _up 的补点）。
  // 不再做任何“笔尖延伸”：多出来的尖梢就是历次反馈里起笔/收笔多余线段的来源。
  // 起笔收尖长度按半径走（≈1.8 倍平均半径，夹 4–11 单位）：旧版固定 22 单位，
  // 粗笔时拖出长长的凸胀箭头尾（Wind 2026-11-02 图1）；续段（cont）不收尖。
  /* 起笔收尖改用前缀平均半径（v0.65.0）：前 24 单位弧长内的半径均值。
     收尖本就只该由起笔局部决定；更重要的是它让几何前缀稳定——书写
     中途按子集算出的定型块与整笔定型在收尖区逐字一致。 */
  let taperAvgR = avgR;
  { let acc = 0, cnt = 0;
    for (let i = 0; i < radii.length; i++) { if (cum[i] > 24 && cnt >= 2) break; acc += radii[i]; cnt++; }
    if (cnt) taperAvgR = acc / cnt; }
  const taperS = stroke.pf?.v===2 || stroke.cont ? 0 : clamp(1.8 * taperAvgR, 4, 14) * (1 + 2.2 * sharp);
  // 收笔收尖（v0.35.0 笔头锐度）：sharp=0 时 taperE=0，与旧版逐字一致；
  // 长度按笔画总长封顶 30%，防短笔画被收尖吃细（v0.22.2 教训）；
  // 跨页续段只有最后一段（endOk）许收，段界不收。
  const taperE = sharp > 0 && stroke.endOk !== false
    ? Math.min(clamp(4.5 * avgR, 8, 30) * sharp, total * 0.5) : 0;
  const floorF = 0.10;
  const rad = radii.map((r, i) => {
    let f0 = taperS ? Math.min(1, cum[i] / taperS) : 1;
    const fe = 1 - Math.pow(1 - f0, 1.6); // 缓动：尖部先胖起来再渐细，像真笔的压感回落
    let sf = floorF + (1 - floorF) * fe;
    if (taperE > 0) {
      const e0 = Math.min(1, (total - cum[i]) / taperE);
      const ee = 1 - Math.pow(1 - e0, 1.6);
      sf *= floorF + (1 - floorF) * ee;
    }
    return stroke.pf?.v===2 ? r : Math.max(r * sf, 0.3);
  });
  return { pts: c, radii: rad, cum };
}
/* 由几何（中心线+半径）生成 [i0, i1] 区间的轮廓 path；切向取全列 ±2 宽模板，
   切片渲染（书写中冻结前缀+活动尾）时接缝处的偏移与整笔渲染一致。 */
function outlinePath(g, i0, i1, precision=2) {
  const c = g.pts, rad = g.radii, n = c.length;
  i0 = Math.max(0, i0); i1 = Math.min(n - 1, i1);
  if (i1 < i0) return '';
  if (g.single || n === 1) {
    const r = rad[0];
    return `M ${c[0][0] - r} ${c[0][1]} a ${r} ${r} 0 1 0 ${2 * r} 0 a ${r} ${r} 0 1 0 ${-2 * r} 0 Z`;
  }
  const left = [], right = [];
  for (let i = i0; i <= i1; i++) {
    const p0 = c[Math.max(0, i - 2)], p1 = c[Math.min(n - 1, i + 2)];
    let dx = p1[0] - p0[0], dy = p1[1] - p0[1];
    const len = Math.hypot(dx, dy) || 1; dx /= len; dy /= len;
    left.push([c[i][0] - dy * rad[i], c[i][1] + dx * rad[i]]);
    right.push([c[i][0] + dy * rad[i], c[i][1] - dx * rad[i]]);
  }
  for (const arr of [left, right]) {
    for (const f of [0.22, 0.15]) {
      const src = arr.map(p => [p[0], p[1]]);
      for (let i = 1; i < arr.length - 1; i++) {
        arr[i][0] = src[i][0] + (src[i - 1][0] + src[i + 1][0] - 2 * src[i][0]) * f;
        arr[i][1] = src[i][1] + (src[i - 1][1] + src[i + 1][1] - 2 * src[i][1]) * f;
      }
    }
  }
  const smooth = arr => {
    let d = `M ${arr[0][0].toFixed(precision)} ${arr[0][1].toFixed(precision)}`;
    for (let i = 1; i < arr.length - 1; i++) {
      const mx = (arr[i][0] + arr[i + 1][0]) / 2, my = (arr[i][1] + arr[i + 1][1]) / 2;
      d += ` Q ${arr[i][0].toFixed(precision)} ${arr[i][1].toFixed(precision)} ${mx.toFixed(precision)} ${my.toFixed(precision)}`;
    }
    const last = arr[arr.length - 1];
    d += ` L ${last[0].toFixed(precision)} ${last[1].toFixed(precision)}`;
    return d;
  };
  if (left.length === 1) return '';
  // 端帽（v0.25.0 改）：旧版沿切向探出单个尖点（0.85r），轮廓两边在尖点相遇
  // 成箭头/叶形（Wind 图1 两端都是这种尖）。改三点圆弧（±50°+顶点，半径 r），
  // 过 smooth 后是真正的半圆收头。切片边界处的帽被相邻切片覆盖，不露馅。
  const tanAt = idx => {
    const a = c[Math.max(0, idx - 2)], b = c[Math.min(n - 1, idx + 2)];
    let dx = b[0] - a[0], dy = b[1] - a[1];
    const l = Math.hypot(dx, dy) || 1;
    return [dx / l, dy / l];
  };
  const tE = tanAt(i1), tS = tanAt(i0);
  const cap = (idx, tan, dirSign, angles) => {
    const cx = c[idx][0], cy = c[idx][1], r = rad[idx];
    const nx = -tan[1], ny = tan[0];
    return angles.map(deg => {
      const a2 = deg * Math.PI / 180, co = Math.cos(a2) * dirSign, si = Math.sin(a2);
      return [cx + (tan[0] * co + nx * si) * r, cy + (tan[1] * co + ny * si) * r];
    });
  };
  const leftArr = left.concat(cap(i1, tE, 1, [50, 0, -50]));
  const rightArr = right.slice().reverse().concat(cap(i0, tS, -1, [-50, 0, 50]));
  return smooth(leftArr) + ' ' + smooth(rightArr).replace(/^M /, 'L ') + ' Z';
}
function bakeGx(stroke) {
  // 落笔时把成品几何（平滑后的中心线+半径）烘焙进笔迹：渲染与橡皮切分都用它，
  // 剩余笔迹永不重算几何（对齐 Freenotes 的矢量切除，擦除时形状不漂移）
  if (stroke.tool !== 'pen' || stroke.gx) return;
  const g = buildStrokeGeometry(stroke);
  if (g) stroke.gx = { pts: g.pts, radii: g.radii, single: !!g.single };
}
function strokePathD(stroke) {
  if (stroke.nd) return stroke.nd;
  const g = stroke.gx && stroke.gx.pts && stroke.gx.pts.length
    ? { pts: stroke.gx.pts, radii: stroke.gx.radii, single: !!stroke.gx.single }
    : buildStrokeGeometry(stroke);
  if (!g) return '';
  return outlinePath(g, 0, g.pts.length - 1, stroke.pf?.v===2 ? 4 : 2);
}
function strokeSvg(stroke) {
  // 路径字符串缓存：整页重绘（橡皮/套索拖动时每帧发生）时，未变的笔迹
  // 不再重算几何（样条+轮廓是最贵的部分）；点列/笔宽被改动处负责 delete _svg
  if (stroke._svg) return stroke._svg;
  const s = strokeSvgRaw(stroke);
  stroke._svg = s;
  return s;
}
function strokeSvgHlUnder(stroke) {
  const _term = typeof document !== 'undefined' && document.documentElement && document.documentElement.dataset && document.documentElement.dataset.skin === 'terminus';
  if (_term) return ''; /* 深色纸无需底层压暗带，单用顶层 screen 提亮 */
  const pts = stroke.pts;
  if (!pts || pts.length === 0) return '';
  const d = strokePathD(stroke);
  if (pts.length === 1 && !d) return `<circle cx="${pts[0][0]}" cy="${pts[0][1]}" r="${stroke.width / 2}" fill="${stroke.color}" opacity="0.32"/>`;
  if (d) return `<path d="${d}" fill="${stroke.color}" opacity="0.32"/>`;
  const dl = pts.map((p, i) => `${i ? 'L' : 'M'} ${p[0].toFixed(2)} ${p[1].toFixed(2)}`).join(' ');
  return `<path d="${dl}" fill="none" stroke="${stroke.color}" stroke-width="${stroke.width}" stroke-linecap="round" stroke-linejoin="round" opacity="0.32"/>`;
}
function strokeSvgHlOver(stroke) {
  const _term = typeof document !== 'undefined' && document.documentElement && document.documentElement.dataset && document.documentElement.dataset.skin === 'terminus';
  const pts = stroke.pts;
  if (!pts || pts.length === 0) return '';
  const op = _term ? '0.46' : '0.62';
  const d = strokePathD(stroke);
  if (pts.length === 1 && !d) return `<circle cx="${pts[0][0]}" cy="${pts[0][1]}" r="${stroke.width / 2}" fill="${stroke.color}" opacity="${op}" style="mix-blend-mode:screen"/>`;
  if (d) return `<path d="${d}" fill="${stroke.color}" opacity="${op}" style="mix-blend-mode:screen"/>`;
  const dl = pts.map((p, i) => `${i ? 'L' : 'M'} ${p[0].toFixed(2)} ${p[1].toFixed(2)}`).join(' ');
  return `<path d="${dl}" fill="none" stroke="${stroke.color}" stroke-width="${stroke.width}" stroke-linecap="round" stroke-linejoin="round" opacity="${op}" style="mix-blend-mode:screen"/>`;
}
function strokeSvgRaw(stroke) {
  const _term = typeof document !== 'undefined' && document.documentElement && document.documentElement.dataset && document.documentElement.dataset.skin === 'terminus';
  const _col = (_term && typeof window !== 'undefined' && window.__adaptInkColor) ? window.__adaptInkColor(stroke.color) : stroke.color;
  if (stroke.tool === 'highlighter') {
    const u = strokeSvgHlUnder(stroke), o = strokeSvgHlOver(stroke);
    return u ? `<g>${u}${o}</g>` : o;
  }
  return `<path d="${strokePathD(stroke)}" fill="${_col}"/>`;
}

/* 命名空间导出：浏览器挂 HelixInkCore，Node 供离线回放/验证脚本 require。 */
/* ===== 增量几何（live 专用，v1.8.115）：治大比例书写迟钝的根 ——
   原 live 每帧对整笔做全量 buildStrokeGeometry：样条/重采样/压感平滑/中心线
   调理全按整笔点数付账，放大倍数越大页面坐标笔画越长、每帧越贵，墨迹追不上笔尖。
   本实现利用管线的前缀稳定性：原始点只追加时，预平滑（局部模板）、样条分段、
   弧长重采样（步进相位由检查点延续）、压感平滑（局部模板）算出的前缀永不改变，
   逐帧增量推进并冻结；每帧只重算笔尖尾窗（调理窗口 + Chaikin 尾 + 收尖尾）。
   全局耦合只剩调理强度 strength（随平均半径漂移）——冻结区沿用冻结时刻的强度，
   与既有「绘制分块冻结」接受的是同一量级偏差；定型（final）仍走全量构建，逐字不变。
   cache 由调用方按笔迹持有（overlay/temp 两路各一份），键校验不过即重置。 */
function _giNewCache() {
  return { on: true, ptsRef: null, width: 0, tool: '', gam: 1, stab: 1, sharp: 0, cont: false, endOk: undefined, rawSeen: 0,
    /* stab>0 冻结状态 */ rawF: 0, rawPtsF: [], ddF: [], ddNext: 0, denseF: [], denseSeg: 0,
    walk: null, resF: [], prRawF: [], prF: [], radF: [], radSumF: 0, ctrF: [], chkPtsF: [], chkCumF: [], chkRadF: [], chkSegC: 0, chkSegR: 0,
    /* stab<=0 冻结状态 */ dzArr: [], dzNext: 0, dzCumF: [], dzRadSumF: 0 };
}
function _giPreSmoothAt(raw, i, ex, N) {
  if (i <= 0 || i >= N - 1 || ex <= 0) return [raw[i][0], raw[i][1], raw[i][2]];
  const a = Math.max(0, i - ex), b = Math.min(N - 1, i + ex);
  let cur = [];
  for (let j = a; j <= b; j++) cur.push([raw[j][0], raw[j][1], raw[j][2]]);
  for (let pass = 0; pass < ex; pass++) {
    const src = cur.map(p => [p[0], p[1], p[2]]);
    const lo = Math.max(a + 1, 1), hi = Math.min(b - 1, N - 2);
    for (let j = lo; j <= hi; j++) {
      const s = src[j - a], sm = src[j - a - 1], sp = src[j - a + 1];
      const ax = s[0] - sm[0], ay = s[1] - sm[1];
      const bx = sp[0] - s[0], by = sp[1] - s[1];
      const la = Math.hypot(ax, ay) || 1, lb = Math.hypot(bx, by) || 1;
      const bendA = Math.acos(clamp((ax * bx + ay * by) / (la * lb), -1, 1));
      const w = 0.25 * (0.35 + 0.65 * clamp(1 - bendA / 0.7, 0, 1));
      if (w > 0.01) cur[j - a] = [s[0] + (sm[0] + sp[0] - 2 * s[0]) * w, s[1] + (sm[1] + sp[1] - 2 * s[1]) * w, s[2]];
    }
  }
  return cur[i - a];
}
function _giWalkStep(st, cur, step, out) {
  let segLen = dist(st.prev[0], st.prev[1], cur[0], cur[1]);
  let cx = st.prev[0], cy = st.prev[1], cp = st.prev[2] == null ? 0.5 : st.prev[2];
  while (st.carry + segLen >= step && segLen > 0) {
    const need = step - st.carry; const t = need / segLen;
    cx = cx + (cur[0] - cx) * t; cy = cy + (cur[1] - cy) * t;
    cp = cp + ((cur[2] == null ? 0.5 : cur[2]) - cp) * t;
    out.push([cx, cy, cp]);
    segLen = dist(cx, cy, cur[0], cur[1]);
    st.carry = 0;
  }
  st.carry += segLen;
  st.prev = cur;
}
/* 压感平滑在索引 i 处的精确值：全管线是局部模板（K5×2 + [1,2,1]×(1+extra)），
   在 [i-Rp, i+Rp] 窗口上逐字复刻各遍（含 0 端钳制、端点不写），中心值精确。 */
function _giPrAt(prRaw, i, n, stab) {
  if (i === 0 || i === n - 1) return prRaw[i];
  const Rp = 5 + (stab > 1 ? Math.round((stab - 1) * 2) : 0);
  const a = Math.max(0, i - Rp), b = Math.min(n - 1, i + Rp);
  let cur = prRaw.slice(a, b + 1);
  const passes = [];
  passes.push([1, 2, 3, 2, 1]); passes.push([1, 2, 3, 2, 1]); passes.push([1, 2, 1]);
  if (stab > 1) { const e2 = Math.round((stab - 1) * 2); for (let k = 0; k < e2; k++) passes.push([1, 2, 1]); }
  for (const K of passes) {
    const src = cur.slice();
    const r = (K.length - 1) / 2;
    for (let j = Math.max(a + 1, 1); j <= Math.min(b - 1, n - 2); j++) {
      let acc = 0, wsum = 0;
      for (let k = -r; k <= r; k++) { const jj = Math.min(n - 1, Math.max(0, j + k)); const w = K[k + r]; acc += src[jj - a] * w; wsum += w; }
      cur[j - a] = acc / wsum;
    }
  }
  return cur[i - a];
}
/* 中心线调理在窗口 [a,b] 上的逐字复刻（bend 只算一次、Jacobi 遍），返回调理后的窗口中心 */
function _giCondition(win, strength, stab, passes) {
  const n = win.length;
  if (strength <= 0.02 || n < 3) return win.map(p => [p[0], p[1], p[2]]);
  const bend = new Array(n).fill(0);
  for (let i = 1; i < n - 1; i++) {
    const ax = win[i][0] - win[i - 1][0], ay = win[i][1] - win[i - 1][1];
    const bx = win[i + 1][0] - win[i][0], by = win[i + 1][1] - win[i][1];
    const la = Math.hypot(ax, ay) || 1, lb = Math.hypot(bx, by) || 1;
    bend[i] = Math.acos(clamp((ax * bx + ay * by) / (la * lb), -1, 1));
  }
  let pts = win.map(p => [p[0], p[1], p[2]]);
  for (let pass = 0; pass < passes; pass++) {
    const src = pts.map(p => [p[0], p[1], p[2]]);
    for (let i = 1; i < n - 1; i++) {
      const w = Math.min(0.6, 0.25 * strength * clamp(1 - bend[i] / 0.9, 0.05, 1) * (0.35 + 0.65 * stab));
      pts[i][0] = src[i][0] + (src[i - 1][0] + src[i + 1][0] - 2 * src[i][0]) * w;
      pts[i][1] = src[i][1] + (src[i - 1][1] + src[i + 1][1] - 2 * src[i][1]) * w;
    }
  }
  return pts;
}
function buildStrokeGeometryInc(stroke, cache) {
  const raw = stroke.pts;
  if (!cache || stroke.tool !== 'pen' || !raw || raw.length < 48) return buildStrokeGeometry(stroke, { final: false });
  const pf = stroke.pf || {};
  const gam = pf.g || 1, stab = pf.s == null ? 1 : pf.s, sharp = pf.sh || 0;
  const prMin = pf.v===2 ? 1-.9*clamp(pf.pr,0,1) : pf.pr == null ? 0.30 : (0.96 - 0.86 * clamp(pf.pr, 0, 1));
  const prSpan = 1 - prMin;
  if (cache.ptsRef !== raw || cache.width !== stroke.width || cache.tool !== stroke.tool || cache.gam !== gam || cache.stab !== stab || cache.sharp !== sharp || cache.prMin !== prMin || cache.cont !== !!stroke.cont || cache.endOk !== stroke.endOk || raw.length < cache.rawSeen) {
    const fresh = _giNewCache();
    for (const k in fresh) cache[k] = fresh[k];
    cache.ptsRef = raw; cache.width = stroke.width; cache.tool = stroke.tool;
    cache.gam = gam; cache.stab = stab; cache.sharp = sharp; cache.prMin = prMin; cache.cont = !!stroke.cont; cache.endOk = stroke.endOk;
  }
  cache.rawSeen = raw.length;
  const N = raw.length, half = stroke.width / 2, step = clamp(stroke.width * 0.45, 1.0, 4.5);
  const pCurve = p => gam === 1 ? p : Math.pow(p, 1 / gam);
  const radOf = pr => half * (prMin + prSpan * (pf.v===2?pr:Math.pow(pr, 0.8)));
  try {
    if (stab <= 0) return _giStab0(stroke, cache, { N, half, pCurve, radOf });
    return _giStabPos(stroke, cache, { N, half, step, gam, stab, sharp, pCurve, radOf });
  } catch (e) {
    cache.on = false;
    return buildStrokeGeometry(stroke, { final: false });
  }
}
function _giStabPos(stroke, cache, C) {
  const raw = stroke.pts, { N, half, step, stab, sharp, pCurve, radOf } = C;
  const exPre = stab > 1 ? Math.min(3, Math.round((stab - 1) * 1.5)) : 0;
  /* A1 预平滑冻结：索引 i 在 raw[i+exPre] 存在后定型（端点规则与全量一致） */
  const rawTarget = stab > 1 ? Math.max(0, N - exPre) : N;
  while (cache.rawF < rawTarget) {
    const i = cache.rawF;
    cache.rawPtsF.push(stab > 1 ? _giPreSmoothAt(raw, i, exPre, N) : [raw[i][0], raw[i][1], raw[i][2]]);
    cache.rawF++;
  }
  /* A2 样条去重冻结（≥0.8、留首个，与 splineSample 逐字一致） */
  while (cache.ddNext < cache.rawF) {
    const p = cache.rawPtsF[cache.ddNext]; cache.ddNext++;
    const np = [p[0], p[1], p[2] == null ? 0.5 : p[2]];
    if (!cache.ddF.length) cache.ddF.push(np);
    else { const l = cache.ddF[cache.ddF.length - 1]; if (Math.hypot(np[0] - l[0], np[1] - l[1]) >= 0.8) cache.ddF.push(np); }
  }
  if (cache.ddF.length < 3) return buildStrokeGeometry(stroke, { final: false });
  /* 尾部 rawPts（未冻结部分，本帧现算） */
  const rawTail = [];
  for (let i = cache.rawF; i < N; i++) rawTail.push(stab > 1 ? _giPreSmoothAt(raw, i, exPre, N) : [raw[i][0], raw[i][1], raw[i][2]]);
  /* 尾部 dd：从冻结 dd 的 lastKept 继续去重 */
  const ddTail = [];
  { let last = cache.ddF[cache.ddF.length - 1];
    for (const p of rawTail) { const np = [p[0], p[1], p[2] == null ? 0.5 : p[2]]; if (Math.hypot(np[0] - last[0], np[1] - last[1]) >= 0.8) { ddTail.push(np); last = np; } } }
  const ddAll = cache.ddF.concat(ddTail);
  if (ddAll.length < 3) return buildStrokeGeometry(stroke, { final: false });
  /* A3 样条分段冻结：分段 j 在 dd[j+2] 冻结后定型 */
  const segTarget = Math.max(0, cache.ddF.length - 2);
  if (!cache.denseF.length && cache.ddF.length) cache.denseF.push(cache.ddF[0]);
  while (cache.denseSeg < segTarget) {
    const j = cache.denseSeg;
    const p0 = cache.ddF[Math.max(0, j - 1)], p1 = cache.ddF[j], p2 = cache.ddF[j + 1], p3 = cache.ddF[j + 2];
    const chord = Math.hypot(p2[0] - p1[0], p2[1] - p1[1]);
    crSegment(p0, p1, p2, p3, Math.max(1, Math.ceil(chord / step)), cache.denseF);
    cache.denseSeg++;
  }
  /* 尾部 dense：未冻结分段本帧现算（末段 p3 钳制与全量一致） */
  const denseTail = [];
  for (let j = cache.denseSeg; j < ddAll.length - 1; j++) {
    const p0 = ddAll[Math.max(0, j - 1)], p1 = ddAll[j], p2 = ddAll[j + 1], p3 = ddAll[Math.min(ddAll.length - 1, j + 2)];
    const chord = Math.hypot(p2[0] - p1[0], p2[1] - p1[1]);
    crSegment(p0, p1, p2, p3, Math.max(1, Math.ceil(chord / step)), denseTail);
  }
  const denseAll = cache.denseF.concat(denseTail);
  /* A4 重采样冻结：步进状态（prev/carry）检查点延续，与全量逐字一致 */
  if (!cache.walk && cache.denseF.length) {
    cache.resF.push([cache.denseF[0][0], cache.denseF[0][1], cache.denseF[0][2] == null ? 0.5 : cache.denseF[0][2]]);
    cache.prRawF.push(pCurve(clamp(cache.resF[0][2], 0, 1)));
    cache.walk = { di: 1, prev: cache.denseF[0], carry: 0 };
  }
  if (!cache.walk) return buildStrokeGeometry(stroke, { final: false });
  while (cache.walk.di < cache.denseF.length) {
    const before = cache.resF.length;
    _giWalkStep(cache.walk, cache.denseF[cache.walk.di], step, cache.resF);
    for (let k = before; k < cache.resF.length; k++) cache.prRawF.push(pCurve(clamp(cache.resF[k][2], 0, 1)));
    cache.walk.di++;
  }
  /* 尾部 res：从检查点续走（状态克隆，不污染冻结状态）+ 末点补推规则 */
  const resTail = [];
  { const st = { prev: cache.walk.prev, carry: cache.walk.carry };
    for (let d = cache.walk.di; d < denseAll.length; d++) _giWalkStep(st, denseAll[d], step, resTail);
    const lastD = denseAll[denseAll.length - 1];
    const lp = resTail.length ? resTail[resTail.length - 1] : cache.resF[cache.resF.length - 1];
    if (lp && dist(lp[0], lp[1], lastD[0], lastD[1]) > 0.4) resTail.push([lastD[0], lastD[1], lastD[2] == null ? 0.5 : lastD[2]]); }
  const resAll = cache.resF.concat(resTail);
  if (resAll.length < 3) return buildStrokeGeometry(stroke, { final: false });
  const prRawTail = resTail.map(p => pCurve(clamp(p[2], 0, 1)));
  const prRawAll = cache.prRawF.concat(prRawTail);
  /* A5 压感平滑冻结：i 之后留 Rp+1 个冻结重采样点才定型（避开末端钳制） */
  const Rp = 5 + (stab > 1 ? Math.round((stab - 1) * 2) : 0);
  const prTarget = Math.max(0, cache.resF.length - Rp - 1);
  while (cache.prF.length < prTarget) {
    const v = _giPrAt(cache.prRawF, cache.prF.length, cache.resF.length, stab);
    const rv = radOf(v);
    cache.prF.push(v); cache.radF.push(rv); cache.radSumF += rv;
  }
  /* 尾部 pr/半径 + 全笔平均半径（与全量同口径：当前全部重采样点） */
  const n = resAll.length;
  const radiiTail = [];
  let radSumTail = 0;
  for (let i = cache.prF.length; i < n; i++) { const r = radOf(_giPrAt(prRawAll, i, n, stab)); radiiTail.push(r); radSumTail += r; }
  const radiiAll = cache.radF.concat(radiiTail);
  const avgR = (cache.radSumF + radSumTail) / n;
  const strength = clamp((1.35 - avgR * 0.30) * stab, 0, 1);
  const passes = strength > 0.55 ? 2 + (stab > 1 ? Math.round((stab - 1) * 4) : 0) : 1;
  /* A6 中心线调理冻结（批窗口推进；强度用冻结帧口径，与绘制冻结同级偏差） */
  const Pmax = 2 + (stab > 1 ? 8 : 0);
  const ctrTarget = Math.max(0, cache.resF.length - Pmax - 1);
  if (ctrTarget > cache.ctrF.length) {
    const a = Math.max(0, cache.ctrF.length - Pmax - 2);
    const b = Math.min(cache.resF.length - 1, ctrTarget + Pmax + 1);
    const win = _giCondition(cache.resF.slice(a, b + 1), strength, stab, passes);
    for (let i = cache.ctrF.length; i < ctrTarget; i++) cache.ctrF.push(win[i - a]);
  }
  /* 中心线组装：冻结前缀 + 尾窗调理（窗口左缘留 Pmax+2 锥 margin） */
  let centersAll;
  if (cache.ctrF.length >= n) centersAll = cache.ctrF.slice(0, n);
  else {
    const a = Math.max(0, cache.ctrF.length - Pmax - 2);
    const win = _giCondition(resAll.slice(a), strength, stab, passes);
    centersAll = cache.ctrF.concat(win.slice(cache.ctrF.length - a));
  }
  /* A7 Chaikin 冻结（中心段与半径段分别推进） */
  if (!cache.chkPtsF.length && cache.ctrF.length) { cache.chkPtsF.push([cache.ctrF[0][0], cache.ctrF[0][1]]); cache.chkCumF.push(0); }
  const segCTarget = Math.max(0, cache.ctrF.length - 1);
  while (cache.chkSegC < segCTarget) {
    const j = cache.chkSegC, A = cache.ctrF[j], Bp = cache.ctrF[j + 1];
    const q = [A[0] * 0.75 + Bp[0] * 0.25, A[1] * 0.75 + Bp[1] * 0.25], r = [A[0] * 0.25 + Bp[0] * 0.75, A[1] * 0.25 + Bp[1] * 0.75];
    const last = cache.chkPtsF[cache.chkPtsF.length - 1], lc = cache.chkCumF[cache.chkCumF.length - 1];
    cache.chkPtsF.push(q); cache.chkCumF.push(lc + dist(last[0], last[1], q[0], q[1]));
    cache.chkPtsF.push(r); cache.chkCumF.push(cache.chkCumF[cache.chkCumF.length - 1] + dist(q[0], q[1], r[0], r[1]));
    cache.chkSegC++;
  }
  const segRTarget = Math.max(0, Math.min(cache.prF.length, cache.ctrF.length) - 1);
  if (!cache.chkRadF.length && cache.prF.length) cache.chkRadF.push(cache.radF[0]);
  while (cache.chkSegR < segRTarget) {
    const j = cache.chkSegR, ra = cache.radF[j], rb = cache.radF[j + 1];
    cache.chkRadF.push(ra * 0.75 + rb * 0.25, ra * 0.25 + rb * 0.75);
    cache.chkSegR++;
  }
  /* Chaikin 组装 */
  const postPts = cache.chkPtsF.slice();
  const postCum = cache.chkCumF.slice();
  if (!postPts.length) { postPts.push([centersAll[0][0], centersAll[0][1]]); postCum.push(0); }
  for (let j = cache.chkSegC; j < centersAll.length - 1; j++) {
    const A = centersAll[j], Bp = centersAll[j + 1];
    const q = [A[0] * 0.75 + Bp[0] * 0.25, A[1] * 0.75 + Bp[1] * 0.25], r = [A[0] * 0.25 + Bp[0] * 0.75, A[1] * 0.25 + Bp[1] * 0.75];
    const last = postPts[postPts.length - 1];
    postPts.push(q); postCum.push(postCum[postCum.length - 1] + dist(last[0], last[1], q[0], q[1]));
    postPts.push(r); postCum.push(postCum[postCum.length - 1] + dist(q[0], q[1], r[0], r[1]));
  }
  { const lp = centersAll[centersAll.length - 1], last = postPts[postPts.length - 1];
    postPts.push([lp[0], lp[1]]); postCum.push(postCum[postCum.length - 1] + dist(last[0], last[1], lp[0], lp[1])); }
  const postRad = cache.chkRadF.slice();
  if (!postRad.length) postRad.push(radiiAll[0]);
  for (let j = cache.chkSegR; j < radiiAll.length - 1; j++) postRad.push(radiiAll[j] * 0.75 + radiiAll[j + 1] * 0.25, radiiAll[j] * 0.25 + radiiAll[j + 1] * 0.75);
  postRad.push(radiiAll[radiiAll.length - 1]);
  /* 收尖：起笔用前缀平均半径（与全量同公式）；冻结半径只乘起笔因子，收笔因子逐帧只作用尾部 */
  const total = postCum[postCum.length - 1] || 1;
  let taperAvgR = avgR;
  { let acc = 0, cnt = 0;
    for (let i = 0; i < postRad.length; i++) { if (postCum[i] > 24 && cnt >= 2) break; acc += postRad[i]; cnt++; }
    if (cnt) taperAvgR = acc / cnt; }
  const taperS = stroke.pf?.v===2 || stroke.cont ? 0 : clamp(1.8 * taperAvgR, 4, 14) * (1 + 2.2 * sharp);
  const taperE = sharp > 0 && stroke.endOk !== false ? Math.min(clamp(4.5 * avgR, 8, 30) * sharp, total * 0.5) : 0;
  const floorF = 0.10;
  const frozenPost = cache.chkRadF.length;
  const rad = postRad.map((r, i) => {
    let sf = 1;
    if (taperS && postCum[i] < taperS) { const f0 = postCum[i] / taperS; sf = floorF + (1 - floorF) * (1 - Math.pow(1 - f0, 1.6)); }
    if (taperE > 0 && i >= frozenPost) { const e0 = Math.min(1, (total - postCum[i]) / taperE); sf *= floorF + (1 - floorF) * (1 - Math.pow(1 - e0, 1.6)); }
    return stroke.pf?.v===2 ? r : Math.max(r * sf, 0.3);
  });
  return { pts: postPts, radii: rad, cum: postCum, _frz: cache.resF.length, _tot: n };
}
function _giStab0(stroke, cache, C) {
  const raw = stroke.pts, { N, pCurve, radOf } = C;
  /* 去重冻结：留点决定只追加不定型回改（≥0.35、末点强制补入只作用于尾部） */
  while (cache.dzNext < N) {
    const p = raw[cache.dzNext]; cache.dzNext++;
    const np = [p[0], p[1], p[2] == null ? 0.5 : p[2]];
    if (!cache.dzArr.length) { cache.dzArr.push(np); cache.dzCumF.push(0); cache.dzRadSumF = radOf(pCurve(clamp(np[2], 0, 1))); continue; }
    const l = cache.dzArr[cache.dzArr.length - 1];
    if (dist(l[0], l[1], np[0], np[1]) >= 0.35) {
      cache.dzArr.push(np);
      cache.dzCumF.push(cache.dzCumF[cache.dzCumF.length - 1] + dist(l[0], l[1], np[0], np[1]));
      cache.dzRadSumF += radOf(pCurve(clamp(np[2], 0, 1)));
    }
  }
  if (!cache.dzArr.length) return buildStrokeGeometry(stroke, { final: false });
  const ptsAll = cache.dzArr.slice();
  const lp = raw[N - 1], q = ptsAll[ptsAll.length - 1];
  let tailExtra = null;
  if (q && (q[0] !== lp[0] || q[1] !== lp[1])) { tailExtra = [lp[0], lp[1], lp[2] == null ? 0.5 : lp[2]]; ptsAll.push(tailExtra); }
  if (ptsAll.length < 2) return buildStrokeGeometry(stroke, { final: false });
  const n = ptsAll.length;
  let radSum = cache.dzRadSumF;
  if (tailExtra) radSum += radOf(pCurve(clamp(tailExtra[2], 0, 1)));
  const avgR = radSum / n;
  const radiiAll = ptsAll.map(p => radOf(pCurve(clamp(p[2], 0, 1))));
  const cum = cache.dzCumF.slice();
  for (let i = cache.dzArr.length; i < n; i++) cum.push(cum[i - 1] + dist(ptsAll[i][0], ptsAll[i][1], ptsAll[i - 1][0], ptsAll[i - 1][1]));
  const total = cum[n - 1] || 1;
  let taperAvgR = avgR;
  { let acc = 0, cnt = 0;
    for (let i = 0; i < radiiAll.length; i++) { if (cum[i] > 24 && cnt >= 2) break; acc += radiiAll[i]; cnt++; }
    if (cnt) taperAvgR = acc / cnt; }
  const sharp = (stroke.pf && stroke.pf.sh) || 0;
  const taperS = stroke.pf?.v===2 || stroke.cont ? 0 : clamp(1.8 * taperAvgR, 4, 14) * (1 + 2.2 * sharp);
  const taperE = sharp > 0 && stroke.endOk !== false ? Math.min(clamp(4.5 * avgR, 8, 30) * sharp, total * 0.5) : 0;
  const floorF = 0.10, frozenN = cache.dzArr.length;
  const rad = radiiAll.map((r, i) => {
    let sf = 1;
    if (taperS && cum[i] < taperS) { const f0 = cum[i] / taperS; sf = floorF + (1 - floorF) * (1 - Math.pow(1 - f0, 1.6)); }
    if (taperE > 0 && i >= frozenN) { const e0 = Math.min(1, (total - cum[i]) / taperE); sf *= floorF + (1 - floorF) * (1 - Math.pow(1 - e0, 1.6)); }
    return stroke.pf?.v===2 ? r : Math.max(r * sf, 0.3);
  });
  return { pts: ptsAll.map(p => [p[0], p[1]]), radii: rad, cum, _frz: frozenN, _tot: n };
}

const HelixInkCore = { resampleByArc, crSegment, splineSample, shadeColor, buildStrokeGeometry, buildStrokeGeometryInc, outlinePath, bakeGx, strokePathD, strokeSvg, strokeSvgRaw, strokeSvgHlUnder, strokeSvgHlOver };
if (typeof module !== 'undefined' && module.exports) module.exports = HelixInkCore;
