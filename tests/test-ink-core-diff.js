// Helix ink-core 差分与性能验证（交接资产，随项目走，不要只留在临时目录）
//
// 验证对象：app-web/ink-core.js 的增量构建 buildStrokeGeometryInc —— 它是书写中
// live 预览的几何来源；全量构建 buildStrokeGeometry 是抬笔定型的几何来源。
// 项目红线「live 与 final 同几何、已落墨不回改」在本测试里落成四组可测断言。
// 以下基线均为 2026-11-27 对 v1.8.118 代码实测（本机 node，种子固定可复现），
// 优化后只许变小、不许变大；任何一组变大，先解释机制、再谈是否接受。
//
//   A. 冻结稳定性（逐帧比对 Inc 自身输出）：
//      输出下标 ≥24 的冻结条目：中心与半径逐字不变，零容差（全部 60 组态实测
//      终身漂移为 0）。下标 <24 的头部条目在 Inc 介入初期（stroke 级估计量未收敛
//      时冻结）允许一次性沉降：终身中心漂移实测 ≤0.373、半径 ≤0.0366，均只出现
//      在宽 9 + stab 2.5 的极端组态；断言中心 ≤0.4、半径 ≤0.04 并打印实测最大值。
//      沉降只影响 live 预览的笔画头部，抬笔定型走全量构建、不受影响。
//   B. 冻结区 vs 全量构建（整笔完成时比对，这是「抬笔是否跳动」的离线对应物）：
//      stab=0 逐字一致（实测 0）；stab≤1 实测 ≤0.094，断言 ≤0.15；
//      stab=2.5 且笔宽 9 的极端组态实测最高 1.99（sine），断言 ≤2.2——这是已知
//      偏差：冻结区沿用冻结时刻的调理强度（strength 随全笔平均半径漂移），在
//      高 Stability + 粗笔 + 大曲率波峰处与全量口径分叉最大。默认设置 stab=1
//      不在此列。修复方向（如锚定 strength 估计）须经所有者真机验收后才可动。
//   C. 全量构建确定性：同一笔迹两次全量构建结果逐字相同。
//   D. 短笔回退：点数 <48 时 Inc 直接回退全量（{final:false}），结果逐字相同。
// 性能部分只打印不判定：模拟逐帧追加点时，Inc 与「每帧全量」的累计耗时对照
// （基线：4000 点长笔 Inc 约 0.15ms/帧 vs 全量约 1.2ms/帧，本机 node 实测）。
//
// 用法：node tests/test-ink-core-diff.js [ink-core.js 路径]
//   默认路径 ../app-web/ink-core.js（相对本文件）；交接包内默认 ../src/ink-core.js。
'use strict';
const fs = require('fs');
const path = require('path');

let corePath = process.argv[2];
if (!corePath) {
  const cands = [
    path.join(__dirname, '..', 'app-web', 'ink-core.js'),
    path.join(__dirname, '..', 'src', 'ink-core.js'),
    path.join(__dirname, 'ink-core.js'),
  ];
  corePath = cands.find(p => fs.existsSync(p));
}
if (!corePath || !fs.existsSync(corePath)) { console.error('找不到 ink-core.js，请把路径作为参数传入'); process.exit(2); }
const core = require(path.resolve(corePath));
const { buildStrokeGeometry, buildStrokeGeometryInc } = core;
if (typeof buildStrokeGeometry !== 'function' || typeof buildStrokeGeometryInc !== 'function') {
  console.error('ink-core 导出不完整'); process.exit(2);
}

let fails = 0;
const ck = (name, cond, extra) => { console.log((cond ? 'PASS' : 'FAIL') + ' ' + name + (extra ? '  [' + extra + ']' : '')); if (!cond) fails++; };

/* 可复现的伪随机（mulberry32），保证每次跑的笔迹一致 */
function rng(seed) { let a = seed >>> 0; return () => { a |= 0; a = (a + 0x6D2B79F5) | 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; }; }

/* 笔迹生成器：返回完整点列 [[x,y,p],...]，p 为压感 0..1 */
const SHAPES = {
  line(r) { const pts = []; for (let i = 0; i < 500; i++) pts.push([i * 0.9, 100 + Math.sin(i * 0.05) * 2 + (r() - 0.5) * 0.6, 0.35 + 0.5 * Math.min(1, i / 60)]); return pts; },
  sine(r) { const pts = []; for (let i = 0; i < 700; i++) pts.push([i * 0.8, 200 + Math.sin(i * 0.045) * 55, 0.3 + 0.6 * (0.5 + 0.5 * Math.sin(i * 0.02))]); return pts; },
  zigzag(r) { const pts = []; let x = 0, y = 100, dx = 1, dy = 1; for (let i = 0; i < 650; i++) { x += dx * 1.1; y += dy * 2.4; if (i % 55 === 54) dy = -dy; if (i % 130 === 129) dx = -dx; pts.push([x, y, 0.45 + 0.4 * r()]); } return pts; },
  spiral(r) { const pts = []; for (let i = 0; i < 900; i++) { const a = i * 0.055, rad = 8 + i * 0.09; pts.push([300 + Math.cos(a) * rad, 300 + Math.sin(a) * rad, 0.4 + 0.45 * Math.sin(i * 0.03)]); } return pts; },
  scribble(r) { const pts = []; let x = 50; for (let i = 0; i < 800; i++) { x += (i % 40 < 20 ? 1.6 : -1.5); pts.push([x, 150 + Math.sin(i * 0.35) * 16 + (r() - 0.5) * 1.2, 0.3 + 0.55 * r()]); } return pts; },
};

const WIDTHS = [2.2, 4.5, 9];
const PFS = [
  { g: 1, s: 1, sh: 0 },      // 默认笔感
  { g: 1.6, s: 0, sh: 0.5 },  // 原始保真 + 收尖（走 stab=0 冻结路径）
  { g: 1, s: 2.5, sh: 1 },    // 高稳定性（前置保角平滑）+ 强收尖
  { g: 0.8, s: 0.4, sh: 0 },  // 低稳定性
];
const HEAD = 24; // 头部沉降带：输出下标 <24（见文件头 A）

let worstHeadC = 0, worstHeadCTag = '', worstHeadR = 0;
let worstDevNormal = 0, worstDevNormalTag = '', worstDevExtreme = 0, worstDevExtremeTag = '';

function runConfig(shapeName, fullPts, width, pf) {
  const tag = `${shapeName}/w${width}/g${pf.g},s${pf.s},sh${pf.sh}`;
  const stroke = { pts: [], width, tool: 'pen', pf: { g: pf.g, s: pf.s, sh: pf.sh }, cont: false, endOk: false };
  const cache = {}; // 与 ink.js 一致：传普通对象，Inc 内部按键校验自重置
  const birth = new Map(); // 输出下标 -> 首次冻结时的 {x, y, r}
  let prev = null, broken = '';
  const CH = 7; // 每帧追加点数（模拟 pointer 事件合并后的增量）
  for (let n = 0; n < fullPts.length && !broken; n += CH) {
    const upTo = Math.min(fullPts.length, n + CH);
    while (stroke.pts.length < upTo) { const p = fullPts[stroke.pts.length]; stroke.pts.push([p[0], p[1], p[2]]); }
    const g = buildStrokeGeometryInc(stroke, cache);
    if (!g || !g.pts || g.pts.length !== g.radii.length) { broken = '几何形状异常 @' + upTo; break; }
    for (let i = 0; i < g.pts.length; i++) if (!isFinite(g.pts[i][0]) || !isFinite(g.pts[i][1]) || !isFinite(g.radii[i])) { broken = '非有限数值 @' + upTo; break; }
    if (broken) break;
    if (g._frz) for (let i = 0; i < g._frz; i++) if (!birth.has(i)) birth.set(i, { x: g.pts[i][0], y: g.pts[i][1], r: g.radii[i] });
    // A 硬线：下标 ≥HEAD 的冻结条目逐帧逐字不变（中心 + 半径，零容差）
    if (prev && prev._frz > HEAD) {
      const fz = Math.min(prev._frz, g.pts.length);
      for (let i = HEAD; i < fz; i++) {
        if (g.pts[i][0] !== prev.pts[i][0] || g.pts[i][1] !== prev.pts[i][1] || g.radii[i] !== prev.radii[i]) { broken = `下标 ${i} 的冻结条目在 ${upTo} 点帧被改`; break; }
      }
    }
    prev = g;
  }
  ck(tag + ' 冻结稳定性·硬线（A）', !broken, broken || 'ok');
  // A 头部带：终身漂移（首次冻结值 -> 终帧值）
  if (!broken && prev) {
    for (const [i, b] of birth) {
      if (i >= HEAD) continue;
      const dc = Math.hypot(prev.pts[i][0] - b.x, prev.pts[i][1] - b.y);
      const dr = Math.abs(prev.radii[i] - b.r);
      if (dc > worstHeadC) { worstHeadC = dc; worstHeadCTag = tag; }
      if (dr > worstHeadR) worstHeadR = dr;
    }
    // B：整笔完成后，冻结区与全量构建逐点比对
    if (prev._frz > 0) {
      const gf = buildStrokeGeometry(stroke, { final: false });
      const fz = Math.min(prev._frz, gf.pts.length);
      let mx = 0;
      for (let i = 0; i < fz; i++) { const d = Math.hypot(prev.pts[i][0] - gf.pts[i][0], prev.pts[i][1] - gf.pts[i][1]); if (d > mx) mx = d; }
      const extreme = pf.s > 1 && width >= 9;
      if (extreme) { if (mx > worstDevExtreme) { worstDevExtreme = mx; worstDevExtremeTag = tag; } }
      else if (mx > worstDevNormal) { worstDevNormal = mx; worstDevNormalTag = tag; }
    }
  }
}

for (const name of Object.keys(SHAPES)) {
  const pts = SHAPES[name](rng(1234));
  for (const w of WIDTHS) for (const pf of PFS) runConfig(name, pts, w, pf);
}
ck('A 头部带终身中心漂移 ≤ 0.4（基线 0.373）', worstHeadC <= 0.4, '实测 ' + worstHeadC.toFixed(4) + ' @ ' + worstHeadCTag);
ck('A 头部带终身半径漂移 ≤ 0.04（基线 0.0366）', worstHeadR <= 0.04, '实测 ' + worstHeadR.toFixed(4));
ck('B 常规组态冻结区 vs 全量 ≤ 0.15（基线 0.094）', worstDevNormal <= 0.15, '实测 ' + worstDevNormal.toFixed(4) + ' @ ' + worstDevNormalTag);
ck('B 极端组态（stab>1 且宽≥9）冻结区 vs 全量 ≤ 2.2（基线 1.99，已知偏差）', worstDevExtreme <= 2.2, '实测 ' + worstDevExtreme.toFixed(4) + ' @ ' + worstDevExtremeTag);

// C：全量构建确定性
{
  const pts = SHAPES.spiral(rng(77));
  const st = { pts: pts.map(p => p.slice()), width: 4.5, tool: 'pen', pf: { g: 1, s: 1, sh: 0.5 }, cont: false, endOk: true };
  const a = buildStrokeGeometry(st), b = buildStrokeGeometry(st);
  ck('C 全量构建确定性', JSON.stringify(a) === JSON.stringify(b));
}
// D：短笔回退逐字一致
{
  const pts = SHAPES.line(rng(9)).slice(0, 10);
  const st = { pts: pts.map(p => p.slice()), width: 3, tool: 'pen', pf: { g: 1, s: 1, sh: 0 }, cont: false, endOk: false };
  const gi = buildStrokeGeometryInc(st, {});
  const gf = buildStrokeGeometry(st, { final: false });
  ck('D 短笔回退与全量逐字一致', JSON.stringify(gi) === JSON.stringify(gf));
}
// 性能对照（只打印）：4000 点长笔逐帧累计耗时
{
  const r = rng(42); const full = [];
  for (let i = 0; i < 4000; i++) full.push([i * 0.55, 250 + Math.sin(i * 0.03) * 70, 0.35 + 0.5 * (0.5 + 0.5 * Math.sin(i * 0.015))]);
  const mk = () => ({ pts: [], width: 4.5, tool: 'pen', pf: { g: 1, s: 1, sh: 0 }, cont: false, endOk: false });
  let tInc = 0, tFull = 0;
  const st1 = mk(), cache = {};
  for (let n = 0; n < full.length; n += 7) { const u = Math.min(full.length, n + 7); while (st1.pts.length < u) { const p = full[st1.pts.length]; st1.pts.push([p[0], p[1], p[2]]); } const t = process.hrtime.bigint(); buildStrokeGeometryInc(st1, cache); tInc += Number(process.hrtime.bigint() - t) / 1e6; }
  const st2 = mk();
  for (let n = 0; n < full.length; n += 7) { const u = Math.min(full.length, n + 7); while (st2.pts.length < u) { const p = full[st2.pts.length]; st2.pts.push([p[0], p[1], p[2]]); } const t = process.hrtime.bigint(); buildStrokeGeometry(st2, { final: false }); tFull += Number(process.hrtime.bigint() - t) / 1e6; }
  const frames = Math.ceil(full.length / 7);
  console.log(`PERF 4000 点长笔 × ${frames} 帧累计：Inc ${tInc.toFixed(1)}ms（${(tInc / frames).toFixed(2)}ms/帧） vs 每帧全量 ${tFull.toFixed(1)}ms（${(tFull / frames).toFixed(2)}ms/帧）`);
}

console.log(fails ? `\n${fails} 项 FAIL` : '\nALL PASS');
process.exit(fails ? 1 : 0);
