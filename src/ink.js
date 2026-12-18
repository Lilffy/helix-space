'use strict';
/* 笔迹引擎（独立 App 版）：复刻 space-3 已真机验证的手势与整形规则。
   硬规则：
   - 压感笔模式（默认）：pointerType=touch 永远是手指（平移/捏合/点按），绝不落墨；只有 pen / mouse 落墨。
   - 电容笔模式（v0.8.2，设置里切换，本引擎 capMode=true）：电容笔在系统里就是 touch，
     故单 touch 触点按笔处理（落墨/橡皮/套索，压感固定 0.5）；代价是手指单指也会落墨，
     平移改走双指（书写中第二指落下取消当前笔迹转捏合）或手形工具；掌面吞噬规则不变。
   - 手势所有者永不进吞咽集；笔落下先把自身 id 移出吞咽集，可抢占非捏合陈旧手势并先结算。
   - 小鱼际：落下大接触面直接吞；全程复查——长轴中途长到≥34px，或双轴≥26px（须有“中途长出”），
     降级为掌：其平移回滚到手势起点、其参与的捏合取消回弹。
   - 笔在场守卫：笔悬停/落笔/移动/抬起打时间戳，100ms 内单独落下的 touch 吞掉不启平移；
     第二个触点同时落下可提升为捏合。
   - pointercancel 对画笔是提交已写笔迹；lostpointercapture 同样收尾手势。
*/
/* 页面-真纸 1:1 物理映射唯一参考系（96 DPI 标准：1 mm = 96/25.4 px；默认格子边长 8 mm） */
const PX_PER_MM = 96 / 25.4;
const DEFAULT_CELL_MM = 8;
const PAGE_SIZES = { A4: { w: 794, h: 1123, wMm: 210, hMm: 297 }, B5: { w: 665, h: 945, wMm: 176, hMm: 250 } };
const PEN_GUARD_MS = 100; // Wind 2026-10-30 在 space-3 上逐档试定：3s→0.5s→0.3s→0.1s
const MAX_SCALE = 10;

function clamp(v, a, b) { return Math.min(b, Math.max(a, v)); }
function dist(x1, y1, x2, y2) { return Math.hypot(x2 - x1, y2 - y1); }
function strokeId() { return 's' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6); }
/* 点到线段距离 */
function distToSeg(px, py, ax, ay, bx, by) {
  const dx = bx - ax, dy = by - ay, L = dx * dx + dy * dy;
  let t = L ? ((px - ax) * dx + (py - ay) * dy) / L : 0;
  t = clamp(t, 0, 1);
  return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
}
/* 线段与线段的最短距离（相交为 0） */
function segSegDist(a, b, c, d) {
  const cr = (o, p, q) => (p[0] - o[0]) * (q[1] - o[1]) - (p[1] - o[1]) * (q[0] - o[0]);
  const d1 = cr(c, d, a), d2 = cr(c, d, b), d3 = cr(a, b, c), d4 = cr(a, b, d);
  if (((d1 > 0) !== (d2 > 0)) && ((d3 > 0) !== (d4 > 0))) return 0;
  return Math.min(
    distToSeg(a[0], a[1], c[0], c[1], d[0], d[1]),
    distToSeg(b[0], b[1], c[0], c[1], d[0], d[1]),
    distToSeg(c[0], c[1], a[0], a[1], b[0], b[1]),
    distToSeg(d[0], d[1], a[0], a[1], b[0], b[1]));
}
// Use the displayed nonzero-filled outline, including holes, for partial erasure.
// 1/10000 page units keeps the smallest 0.03 mm nib well above quantization.
const CUT_SCALE = 10000;
const cutPoint = (x,y) => ({X:Math.round(x*CUT_SCALE),Y:Math.round(y*CUT_SCALE)});
function inkPolygons(st) {
  if(st.tool==='fill'&&st.rect&&!st.nd){
    const [x,y,w,h]=st.rect.map(v=>+v.toFixed(1)), m=Math.min(w,h);
    const r=Math.min(m/2,+(st.shape==='square'?0:['circle','capsule'].includes(st.shape)?m/2:st.shape==='row'?3:m*.24).toFixed(1));
    if(!r)return [[cutPoint(x,y),cutPoint(x+w,y),cutPoint(x+w,y+h),cutPoint(x,y+h)]];
    const path=[], n=Math.max(8,Math.ceil(Math.PI*Math.sqrt(r/.024)/2));
    for(const [cx,cy,k] of [[x+w-r,y+r,-1],[x+w-r,y+h-r,0],[x+r,y+h-r,1],[x+r,y+r,2]]){
      for(let j=0;j<=n;j++){const a=(k+j/n)*Math.PI/2;path.push(cutPoint(cx+r*Math.cos(a),cy+r*Math.sin(a)));}
    }
    return [path];
  }
  const d = strokePathD(st);
  if (!d) return [];
  const tokens = d.match(/[MLQZa]|[-+]?(?:\d+\.?\d*|\.\d+)(?:e[-+]?\d+)?/gi);
  const paths = [];
  let i=0, ring, x, y;
  const number=()=>Number(tokens[i++]);
  function quad(ax,ay,bx,by,cx,cy,depth) {
    if (depth < 12 && Math.hypot(ax-2*bx+cx,ay-2*by+cy) > .012) {
      const mx=(ax+2*bx+cx)/4, my=(ay+2*by+cy)/4;
      quad(ax,ay,(ax+bx)/2,(ay+by)/2,mx,my,depth+1);
      quad(mx,my,(bx+cx)/2,(by+cy)/2,cx,cy,depth+1);
    } else ring.push(cutPoint(cx,cy));
  }
  while(i<tokens.length) {
    const cmd=tokens[i++];
    if(cmd==='M'||cmd==='L') {
      if(cmd==='M') paths.push(ring=[]);
      x=number(); y=number(); ring.push(cutPoint(x,y));
    } else if(cmd==='Q') {
      const u=number(),v=number(),tx=number(),ty=number();
      quad(x,y,u,v,tx,ty,0); x=tx;y=ty;
    } else if(cmd==='a') {
      // outlinePath's single point is two relative semicircles.
      const r=number(), cy=y;
      i+=4; const dx=number(); i++;
      const n=Math.max(12,Math.ceil(Math.PI*Math.sqrt(r/.024)));
      for(let j=1;j<=n;j++){
        const angle=(dx>0?Math.PI:0)-Math.PI*j/n;
        ring.push(cutPoint(x+dx/2+r*Math.cos(angle),cy+r*Math.sin(angle)));
      }
      x+=dx;
    } else if(cmd!=='Z') throw Error('unsupported ink path');
  }
  return paths.filter(p=>p.length>2);
}
function eraserHull(a,b,r) {
  const path=[], theta=Math.atan2(b[1]-a[1],b[0]-a[0]);
  const n=Math.max(16,Math.ceil(Math.PI*Math.sqrt(r/.024)));
  for (const [p,start] of [[a,theta+Math.PI/2],[b,theta-Math.PI/2]]) {
    for(let i=0;i<=n;i++){
      const t=start+Math.PI*i/n;
      path.push(cutPoint(p[0]+r*Math.cos(t),p[1]+r*Math.sin(t)));
    }
  }
  return path;
}
function polygonD(paths) {
  return paths.map(path=>path.map((p,i)=>(i?'L':'M')+(p.X/CUT_SCALE)+' '+(p.Y/CUT_SCALE)).join('')+'Z').join(' ');
}
function clipInk(st,hull,whole=false) {
  const C=ClipperLib, paths=inkPolygons(st), fill=C.PolyFillType.pftNonZero;
  if (!paths.length) return null;
  function op(type) {
    const c=new C.Clipper(), tree=new C.PolyTree();
    if(!c.AddPaths(paths,C.PolyType.ptSubject,true)||!c.AddPath(hull,C.PolyType.ptClip,true)||
       !c.Execute(type,tree,fill,fill)) throw Error('ink clip failed');
    return C.JS.PolyTreeToExPolygons(tree);
  }
  if(!op(C.ClipType.ctIntersection).length) return null;
  if(whole) return [];
  const pieces=op(C.ClipType.ctDifference);
  return pieces.map(({outer,holes},i)=>{
    const nd=polygonD([outer,...holes]);
    const frag={...st,id:i?strokeId():st.id,nd};
    delete frag._bb; delete frag._svg; delete frag.gx;
    // Keep a spatial proxy for legacy lasso hit tests. Only nd defines the paint.
    frag.pts=outer.map(p=>[p.X/CUT_SCALE,p.Y/CUT_SCALE,.5]);
    return frag;
  });
}
// Sample nearby thin ink together only on a settled view. Never replace saved paths.
function fineInkBatch(pixels,budget) {
  let group=[], colour='', bounds=null, markup='',seen=new Set();
  function flush() {
    if(!group.length)return;
    let sampled=false;
    if(group.length>1 && budget && budget.left>0 && typeof Path2D!=='undefined'){
      const [x,y,r,b]=bounds,w=r-x,h=b-y;
      if(w>0&&h>0&&w*h<=budget.left&&w<=1024&&h<=1024){
        const big=document.createElement('canvas'),out=document.createElement('canvas');
        try {
          const k=w*h<20000?8:4;
          big.width=w*k;big.height=h*k;
          const g=big.getContext('2d');
          g.setTransform(k*pixels,0,0,k*pixels,-x*k,-y*k);
          g.fillStyle=colour;
          for(const d of group)g.fill(new Path2D(d));
          out.width=w;out.height=h;
          const c=out.getContext('2d');
          c.imageSmoothingQuality='high';
          c.drawImage(big,0,0,w,h);
          const url=out.toDataURL('image/png');
          if(url.startsWith('data:image/png')){
            markup+='<image data-fine="1" x="'+x/pixels+'" y="'+y/pixels+'" width="'+w/pixels+'" height="'+h/pixels+'" preserveAspectRatio="none" href="'+url+'"/>';
            sampled=true;budget.left-=w*h;
          }
        } catch(_) { /* retain vector fallback */ }
        finally { big.width=big.height=out.width=out.height=0; }
      }
    }
    if(!sampled)for(const d of group)markup+='<path fill="'+colour+'" d="'+d+'"/>';
    group=[];bounds=null;seen.clear();
  }
  return {
    add(st) {
      if(!budget || st.tool!=='pen'||(st.width*pixels>=2 && st.width>=.2)||!/^#[\da-f]{6}$/i.test(st.color)) return false;
      const d=strokePathD(st);
      if(!d)return false;
      const box=strokeBBox(st);
      const pad=2+st.width*pixels;
      const a=[Math.floor(box[0]*pixels-pad),Math.floor(box[1]*pixels-pad),
        Math.ceil(box[2]*pixels+pad),Math.ceil(box[3]*pixels+pad)];
      if(bounds && ((st.width*pixels>=2&&!seen.has(d))||group.length>=128||colour!==st.color ||
          a[0]>bounds[2]||a[1]>bounds[3]||a[2]<bounds[0]||a[3]<bounds[1]))flush();
      if(seen.has(d))return true;
      seen.add(d);colour=st.color;group.push(d);
      bounds=bounds?a.map((v,i)=>i<2?Math.min(v,bounds[i]):Math.max(v,bounds[i])):a;
      return true;
    },
    drain(){flush();const s=markup;markup='';return s;}
  };
}
function inkMatrix(el) {
  const m=el?.getScreenCTM?.();
  return m ? [m.a,m.b,m.c,m.d,m.e,m.f].map(v=>+v.toFixed(5)) : null;
}
/* 笔迹包围盒（缓存于 st._bb；点列被改动处负责 delete st._bb 使其失效） */
function strokeBBox(st) {
  if (st._bb) return st._bb;
  let x0 = 1e18, y0 = 1e18, x1 = -1e18, y1 = -1e18;
  for (const p of st.pts) {
    if (p[0] < x0) x0 = p[0]; if (p[1] < y0) y0 = p[1];
    if (p[0] > x1) x1 = p[0]; if (p[1] > y1) y1 = p[1];
  }
  st._bb = [x0, y0, x1, y1];
  return st._bb;
}
/* 任意两线段是否相交（严格跨越） */
function segInt(a, b, c, d) {
  const cr = (o, p, q) => (p[0] - o[0]) * (q[1] - o[1]) - (p[1] - o[1]) * (q[0] - o[0]);
  const d1 = cr(c, d, a), d2 = cr(c, d, b), d3 = cr(a, b, c), d4 = cr(a, b, d);
  return ((d1 > 0) !== (d2 > 0)) && ((d3 > 0) !== (d4 > 0));
}
function segIntPoint(a, b, c, d) {
  if (!segInt(a, b, c, d)) return null;
  const den = (b[0] - a[0]) * (d[1] - c[1]) - (b[1] - a[1]) * (d[0] - c[0]);
  if (!den) return null;
  const t = ((c[0] - a[0]) * (d[1] - c[1]) - (c[1] - a[1]) * (d[0] - c[0])) / den;
  return [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t];
}
/* 套索闭合判定（Wind 定版；v0.92.0 灵敏度上调）：①首尾相接（距离<46）；②头尾交叉——轨迹末段
   穿过开头段也算闭合，此时圈 = 交叉点沿轨迹围成的那一圈（交叉点以外的
   头尾巴不算），交叉点沿轨迹的弧长间隔须 ≥70，防起笔抖动自交误判；
   ③近闭合——绕质心扫角 ≥225° 且首尾缺口 ≤2.0 倍平均半径（随手一圈没合
   拢但意图明确），按隐含闭合处理。
   返回 { closed, polyPts }，polyPts 为闭合圈的多边形顶点。 */
function lassoClosure(pts) {
  if (pts.length < 3) return { closed: false, polyPts: pts };
  if (dist(pts[0][0], pts[0][1], pts[pts.length - 1][0], pts[pts.length - 1][1]) < 56) {
    return { closed: true, polyPts: pts };
  }
  const cum = [0];
  for (let i = 1; i < pts.length; i++) cum.push(cum[i - 1] + dist(pts[i][0], pts[i][1], pts[i - 1][0], pts[i - 1][1]));
  const totalArc = cum[cum.length - 1];
  for (let j = pts.length - 2; j >= 1; j--) {
    if (cum[j + 1] < totalArc * 0.55) break;
    for (let i = 0; i < j; i++) {
      if (cum[i] > totalArc * 0.45) break;
      if (j - i < 2) continue; // 相邻段共享顶点，尖角处会被误判成交叉
      if (cum[j] - cum[i] < 60) continue;
      const X = segIntPoint(pts[i], pts[i + 1], pts[j], pts[j + 1]);
      if (X) return { closed: true, polyPts: [X, ...pts.slice(i + 1, j + 1)] };
    }
  }
  // ③近闭合：随手一圈常差一截没合上——轨迹绕质心扫角 ≥190° 且首尾缺口 ≤2.4 倍平均半径，按隐含闭合处理
  if (totalArc >= 80) {
    let cx = 0, cy = 0;
    for (const p of pts) { cx += p[0]; cy += p[1]; }
    cx /= pts.length; cy /= pts.length;
    let sweep = 0, rSum = 0;
    for (const p of pts) rSum += Math.hypot(p[0] - cx, p[1] - cy);
    const meanR = rSum / pts.length || 1;
    for (let i = 1; i < pts.length; i++) {
      const ax = pts[i - 1][0] - cx, ay = pts[i - 1][1] - cy;
      const bx = pts[i][0] - cx, by = pts[i][1] - cy;
      if (Math.hypot(ax, ay) < 4 || Math.hypot(bx, by) < 4) continue;
      sweep += Math.atan2(ax * by - ay * bx, ax * bx + ay * by);
    }
    const gap = dist(pts[0][0], pts[0][1], pts[pts.length - 1][0], pts[pts.length - 1][1]);
    if (Math.abs(sweep) >= 3.32 && gap <= 2.4 * meanR) return { closed: true, polyPts: pts };
  }
  return { closed: false, polyPts: pts };
}
function shiftNdPath(d, dx, dy) {
  if (!d || (!dx && !dy)) return d;
  return d.replace(/([ML])\s*(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)/g, (_, cmd, x, y) =>
    cmd + (+x + dx).toFixed(3) + ' ' + (+y + dy).toFixed(3));
}
/* 套索轨迹的平滑 path（二次曲线穿中点，像笔迹一样顺滑而不是折线）。
   注意：绘制中不闭合（不加 Z）——闭合直线就是用户看到的那条多余虚线；
   是否闭合只在抬笔时按首尾距离判定，不画出来。 */
function lassoPathD(pts) {
  if (!pts.length) return '';
  if (pts.length < 3) return pts.map((p, i) => `${i ? 'L' : 'M'} ${p[0].toFixed(2)} ${p[1].toFixed(2)}`).join(' ');
  let d = `M ${pts[0][0].toFixed(2)} ${pts[0][1].toFixed(2)}`;
  for (let i = 1; i < pts.length - 1; i++) {
    const mx = (pts[i][0] + pts[i + 1][0]) / 2, my = (pts[i][1] + pts[i + 1][1]) / 2;
    d += ` Q ${pts[i][0].toFixed(2)} ${pts[i][1].toFixed(2)} ${mx.toFixed(2)} ${my.toFixed(2)}`;
  }
  const last = pts[pts.length - 1];
  d += ` L ${last[0].toFixed(2)} ${last[1].toFixed(2)}`;
  return d;
}

/* 笔迹几何已抽至 ink-core.js（单一源，2026-11-09）：resampleByArc / crSegment /
   splineSample / shadeColor / buildStrokeGeometry / outlinePath / bakeGx /
   strokePathD / strokeSvg —— 修改几何只改 ink-core.js，本体与测试台共用。 */
let _bgSeq = 0;
function _isTermSkin() {
  return typeof document !== 'undefined' && document.documentElement && document.documentElement.dataset && document.documentElement.dataset.skin === 'terminus';
}
function ensurePageLayers(page) {
  if (!page) return [];
  if (!Array.isArray(page.layers) || !page.layers.length) {
    const ls = [{ id: 'base', kind: 'base', name: 'Blank Paper', visible: true, color: '' }];
    if (page.template === 'lines') ls.push({ id: 'pat-h', kind: 'lines-h', name: 'H-Lines', visible: true, color: '', erases: [] });
    else if (page.template === 'grid') {
      ls.push({ id: 'pat-h', kind: 'lines-h', name: 'H-Lines', visible: true, color: '', erases: [] });
      ls.push({ id: 'pat-v', kind: 'lines-v', name: 'V-Lines', visible: true, color: '', erases: [] });
    } else if (page.template === 'dots') ls.push({ id: 'pat-d', kind: 'dots', name: 'Dots', visible: true, color: '', erases: [] });
    if (page.cornell) ls.push({ id: 'pat-c', kind: 'cornell', name: 'Cornell', visible: true, color: '', erases: [] });
    ls.push({ id: 'ink-1', kind: 'ink', name: 'Notes 1', visible: true, color: '' });
    page.layers = ls;
    page.activeLayerId = 'ink-1';
  }
  if (!page.layers.some(l => l.kind === 'base')) {
    page.layers.unshift({ id: 'base', kind: 'base', name: 'Blank Paper', visible: true, color: '' });
  }
  if (page.imgSrc && !page._imgLayerRemoved && !page.layers.some(l => l.kind === 'image' && l.isPageImg)) {
    const baseIdx = page.layers.findIndex(l => l.kind === 'base');
    page.layers.splice(baseIdx + 1, 0, {
      id: 'page-img', kind: 'image', name: 'Page Image', visible: true,
      src: page.imgSrc, x: page.ox || 0, y: page.oy || 0,
      w: page.imgW || 794, h: page.imgH || 1123, opacity: 1, isPageImg: true
    });
  }
  if (!page.layers.some(l => l.kind === 'ink')) {
    page.layers.push({ id: 'ink-1', kind: 'ink', name: 'Notes 1', visible: true, color: '' });
  }
  const curAct = page.layers.find(l => l.id === page.activeLayerId);
  if (!curAct || curAct.kind === 'base' || curAct.kind === 'image') {
    const inks = page.layers.filter(l => l.kind === 'ink');
    page.activeLayerId = inks.length ? inks[inks.length - 1].id : page.layers[page.layers.length - 1].id;
  }
  return page.layers;
}
function isBlockLayerVisible(page, b) {
  if (!b || !b.layerId || !page || !Array.isArray(page.layers)) return true;
  const L = page.layers.find(l => l.id === b.layerId);
  return !L || L.visible !== false;
}
function pageDefaultInkId(page) {
  const ls = ensurePageLayers(page);
  const f = ls.find(l => l.kind === 'ink');
  return f ? f.id : 'ink-1';
}
function pageActiveLayer(page) {
  const ls = ensurePageLayers(page);
  return ls.find(l => l.id === page.activeLayerId) || ls[ls.length - 1];
}
function paperBaseColor(page) {
  const ls = page && Array.isArray(page.layers) ? page.layers : null;
  const base = ls && ls.find(l => l.kind === 'base');
  if (base && base.color) return base.color;
  return _isTermSkin() ? '#111520' : '#ffffff';
}
function pageCoreGrid(page, w, h, overrideCell) {
  const ls = page && Array.isArray(page.layers) ? page.layers : null;
  const base = ls && ls.find(l => l.kind === 'base');
  const minMargin = 16;
  let cellMm, cell;
  if (overrideCell && overrideCell >= 12) {
    cell = clamp(overrideCell, 12, 120);
    cellMm = Math.round((cell / PX_PER_MM) * 10) / 10;
  } else if (base && base.cellMm && base.cellMm >= 3) {
    cellMm = clamp(Number(base.cellMm), 3, 30);
    cell = cellMm * PX_PER_MM;
  } else if (base && base.cols && base.cols >= 4) {
    const tmp = Math.max(12, Math.floor((w - minMargin) / Math.round(clamp(base.cols, 4, 60))));
    cellMm = Math.round((tmp / PX_PER_MM) * 2) / 2;
    cell = cellMm * PX_PER_MM;
  } else if (base && base.cell && base.cell >= 12) {
    cell = clamp(base.cell, 12, 120);
    cellMm = Math.round((cell / PX_PER_MM) * 10) / 10;
  } else {
    cellMm = DEFAULT_CELL_MM;
    cell = cellMm * PX_PER_MM;
  }
  let ox, oy, cols, rows;
  if (base && base.ox != null && base.oy != null && !overrideCell) {
    ox = base.ox; oy = base.oy;
    cols = Math.max(2, Math.floor((w - ox + 0.5) / cell));
    rows = Math.max(2, Math.floor((h - oy + 0.5) / cell));
  } else {
    cols = Math.max(2, Math.floor((w - minMargin) / cell));
    rows = Math.max(2, Math.floor((h - minMargin) / cell));
    ox = Math.round((w - cols * cell) / 2);
    oy = Math.round((h - rows * cell) / 2);
  }
  const gridW = cols * cell, gridH = rows * cell;
  return {
    cell, cellMm, cols, rows, ox, oy, gridW, gridH,
    x1: ox + gridW, y1: oy + gridH,
    wMm: Math.round((w / PX_PER_MM) * 10) / 10,
    hMm: Math.round((h / PX_PER_MM) * 10) / 10
  };
}
function renderLayerPatternSvg(L, page, w, h, forThumb) {
  if (!L || L.kind === 'base' || L.kind === 'ink') return '';
  if (L.kind === 'image') {
    if (!L.src) return '';
    const op = L.opacity != null ? clamp(Number(L.opacity), 0.05, 1) : 1;
    const ix = Number(L.x) || 0, iy = Number(L.y) || 0;
    const iw = Math.max(4, Number(L.w) || w), ih = Math.max(4, Number(L.h) || h);
    return `<image href="${L.src}" x="${ix.toFixed(1)}" y="${iy.toFixed(1)}" width="${iw.toFixed(1)}" height="${ih.toFixed(1)}" opacity="${op.toFixed(2)}" preserveAspectRatio="none"/>`;
  }
  const term = !forThumb && _isTermSkin();
  const g = pageCoreGrid(page, w, h, L.cell || 0);
  const sp = g.cell;
  const defLine = term ? '#232c45' : '#d6d3d1';
  const defDot = term ? '#334062' : '#c9c4c0';
  const defCLine = term ? '#4a5a82' : '#78716c';
  const baseBg = forThumb ? ((page && page.layers && page.layers.find(x => x.kind === 'base') && page.layers.find(x => x.kind === 'base').color) || '#ffffff') : paperBaseColor(page);
  let body = '';
  const pid = 'lpat' + (++_bgSeq);
  if (L.kind === 'lines-h') {
    const col = L.color || defLine;
    // 精确整行（0..rows），零半格，使用 pattern + 尾线保持极轻量 120Hz 渲染
    body = `<defs><pattern id="${pid}" width="${sp}" height="${sp}" patternUnits="userSpaceOnUse" patternTransform="translate(${g.ox},${g.oy})"><line x1="0" y1="0.5" x2="${sp}" y2="0.5" stroke="${col}" stroke-width="1"/></pattern></defs><rect x="${g.ox}" y="${g.oy}" width="${g.gridW}" height="${g.gridH}" fill="url(#${pid})"/><line x1="${g.ox}" y1="${g.y1}" x2="${g.x1}" y2="${g.y1}" stroke="${col}" stroke-width="1"/>`;
  } else if (L.kind === 'lines-v') {
    const col = L.color || defLine;
    body = `<defs><pattern id="${pid}" width="${sp}" height="${sp}" patternUnits="userSpaceOnUse" patternTransform="translate(${g.ox},${g.oy})"><line x1="0.5" y1="0" x2="0.5" y2="${sp}" stroke="${col}" stroke-width="1"/></pattern></defs><rect x="${g.ox}" y="${g.oy}" width="${g.gridW}" height="${g.gridH}" fill="url(#${pid})"/><line x1="${g.x1}" y1="${g.oy}" x2="${g.x1}" y2="${g.y1}" stroke="${col}" stroke-width="1"/>`;
  } else if (L.kind === 'dots') {
    const col = L.color || defDot;
    const half = (sp / 2).toFixed(2);
    body = `<defs><pattern id="${pid}" width="${sp}" height="${sp}" patternUnits="userSpaceOnUse" patternTransform="translate(${g.ox},${g.oy})"><circle cx="${half}" cy="${half}" r="1.4" fill="${col}"/></pattern></defs><rect x="${g.ox}" y="${g.oy}" width="${g.gridW}" height="${g.gridH}" fill="url(#${pid})"/>`;
  } else if (L.kind === 'cornell') {
    // 康奈尔层（v1.8.185 升级）：可调 2 遮挡块 + 2 分隔线，精准对齐核心底层整格列/行
    const cm = cornellGeom(page, L, w, h, forThumb);
    let parts = '';
    if (cm.showBlocks) {
      parts += `<rect x="0" y="0" width="${cm.cx}" height="${cm.cy}" fill="${cm.blockColor}"/><rect x="0" y="${cm.cy}" width="${w}" height="${Math.max(0, h - cm.cy)}" fill="${cm.blockColor}"/>`;
    }
    if (cm.showLines) {
      parts += `<line x1="${cm.cx}" y1="0" x2="${cm.cx}" y2="${cm.cy}" stroke="${cm.lineColor}" stroke-width="${cm.lineW}"/><line x1="0" y1="${cm.cy}" x2="${w}" y2="${cm.cy}" stroke="${cm.lineColor}" stroke-width="${cm.lineW}"/>`;
    }
    body = parts;
  }
  if (!body) return '';
  if (L.erases && L.erases.length) {
    const mid = 'lmsk' + (++_bgSeq);
    let mPaths = '';
    for (const er of L.erases) {
      if (!er || !er.pts || !er.pts.length) continue;
      const sw = Math.max(4, (er.r || 8) * 2).toFixed(1);
      if (er.pts.length === 1) {
        mPaths += `<circle cx="${er.pts[0][0].toFixed(1)}" cy="${er.pts[0][1].toFixed(1)}" r="${Math.max(2, er.r || 8).toFixed(1)}" fill="#000"/>`;
      } else {
        let d = `M ${er.pts[0][0].toFixed(1)} ${er.pts[0][1].toFixed(1)}`;
        for (let k = 1; k < er.pts.length; k++) d += ` L ${er.pts[k][0].toFixed(1)} ${er.pts[k][1].toFixed(1)}`;
        mPaths += `<path d="${d}" fill="none" stroke="#000" stroke-width="${sw}" stroke-linecap="round" stroke-linejoin="round"/>`;
      }
    }
    return `<defs><mask id="${mid}" maskUnits="userSpaceOnUse" x="0" y="0" width="${w}" height="${h}"><rect x="0" y="0" width="${w}" height="${h}" fill="#fff"/>${mPaths}</mask></defs><g mask="url(#${mid})">${body}</g>`;
  }
  return body;
}
function cornellGeom(page, L, w, h, forThumb) {
  const cg = pageCoreGrid(page, w, h, 0);
  const maxCols = Math.max(1, cg.cols - 2);
  const maxRows = Math.max(1, cg.rows - 2);
  const cueCols = clamp(L && L.cueCols ? Math.round(L.cueCols) : Math.max(1, Math.round(cg.cols * 0.28)), 1, maxCols);
  const sumRows = clamp(L && L.sumRows ? Math.round(L.sumRows) : Math.max(1, Math.round(cg.rows * 0.18)), 1, maxRows);
  const cx = cg.ox + cueCols * cg.cell;
  const cy = cg.oy + (cg.rows - sumRows) * cg.cell;
  const dk = _isTermSkin();
  return {
    cg, cueCols, sumRows, maxCols, maxRows, cx, cy,
    showBlocks: !L || L.showBlocks !== false,
    showLines: !L || L.showLines !== false,
    blockColor: (L && L.blockColor) || paperBaseColor(page),
    lineColor: (L && L.color) || (dk ? 'rgba(148,163,184,.52)' : '#a8a29e'),
    lineW: forThumb ? 2 : ((L && L.lineW) || 1.5)
  };
}
function paperBackground(template, spacing, w, h, cornell, page) {
  // v1.8.180：纸底仅画最底层空白底色（纹样层与康奈尔遮罩层移入 SVG 图层栈按层序渲染，支持独立改色、重排与橡皮局部擦除）
  const bg = page ? paperBaseColor(page) : (_isTermSkin() ? '#111520' : '#ffffff');
  return `<svg width="${w}" height="${h}" viewBox="0 0 ${w} ${h}"><rect x="0" y="0" width="${w}" height="${h}" fill="${bg}"/></svg>`;
}
function fillStrokeSvg(st) {
  if(st.nd)return '<path d="'+st.nd+'" fill="'+st.color+'" fill-opacity="'+(st.opacity??.34)+'"/>';
  const [rx, ry, rw, rh] = st.rect;
  const op = st.opacity != null ? st.opacity : 0.34;
  const sh = st.shape || 'round';
  const m = Math.min(rw, rh);
  const cr = sh === 'square' ? 0 : (sh === 'circle' || sh === 'capsule') ? (m / 2) : (sh === 'row' ? 3 : m * 0.24);
  return `<rect x="${rx.toFixed(1)}" y="${ry.toFixed(1)}" width="${rw.toFixed(1)}" height="${rh.toFixed(1)}" rx="${cr.toFixed(1)}" fill="${st.color}" fill-opacity="${op}"/>`;
}
function pageThumbSvg(page, size) {
  if (page.pw2) size = { w: page.pw2, h: page.ph2 }; /* 扩页：缩略图按扩展尺寸画 */
  const { w, h } = size;
  const ls = ensurePageLayers(page);
  const defInk = pageDefaultInkId(page);
  const baseL = ls.find(l => l.kind === 'base');
  const bg = (baseL && baseL.color) || '#ffffff';
  let s = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}">`;
  s += `<rect x="0" y="0" width="${w}" height="${h}" fill="${bg}"/>`;
  for (const b of page.blocks || []) {
    if (!isBlockLayerVisible(page, b)) continue;
    if (b.src) s += `<image href="${b.src}" x="${b.x}" y="${b.y}" width="${b.w}" height="${b.h}" preserveAspectRatio="none"/>`;
  }
  const sts = page.strokes || [];
  for (const L of ls) {
    if (L.kind === 'base' || L.visible === false) continue;
    s += renderLayerPatternSvg(L, page, w, h, true);
    for (const st of sts) {
      if ((st.layerId || defInk) !== L.id) continue;
      if (st.tool === 'fill' && st.rect) {
        s += fillStrokeSvg(st);
      } else s += strokeSvg(st);
    }
  }
  s += '</svg>';
  return 'data:image/svg+xml;utf8,' + encodeURIComponent(s);
}

/* ---------- 引擎 ---------- */
class InkEngine {
  constructor(wrap, cb) {
    this.wrap = wrap;
    this.cb = cb || {};
    this.stage = document.getElementById('stage');
    this.tool = 'pen';
    this.penMode = 'free'; /* 圆珠笔模式：free 自由写 / row 填一行 / cell 填一格 */
    this.penCellShape = 'square'; /* 圆珠笔填格形状：square / round / circle / capsule */
    this.hlMode = 'free'; /* 荧光笔模式：free 自由画 / row 填一整行 / cell 填一整格 */
    this.hlCellShape = 'square'; /* 荧光笔填格形状：square / round / circle / capsule */
    this.snapEnabled = true; /* 左下边缘磁力吸附核心底层网格 */
    this.stampShape = 'star'; this.stampSize = 26; this.shapeDrag = null;
    this.color = '#1c1917';
    this.size = 3.2;
    this.doc = null; this.pages = [];
    this.pageEls = []; this.svgEls = []; this.blockEls = [];
    this.tx = 0; this.ty = 0; this.scale = 1; this.minScale = 0.25;
    this.curPage = 0;
    this.history = []; this.redoStack = [];
    this.touches = new Map();       // id -> touch record
    this.swallowed = new Set();     // 被吞触点 id
    this.guarded = new Set();       // 笔守卫吞掉的触点 id
    this.lastPenActivity = 0;
    this.capMode = false; // 电容笔模式（设置里切换，app.js 从 localStorage 注入）
    this.viewLock = false; // 角标视图锁（v1.8.90，app.js 从 localStorage 注入）
    this.pan = null; this.pinch = null; this.ink = null; this.lasso = null;
    this.panCand = null; this.lastStrokeEnd = 0; // 待定平移候选 + 最近抬笔时刻（v0.82 掌触守卫）
    this.captureArm = false; this.capture = null; this.onCircle = null;
    this.selection = null;          // {page, ids:Set}
    this.reboundAnim = null;
    this._suspended = new Set(); this._pageDirty = new Set(); // 笔迹窗口化：带外页挂起/待补渲（v1.8.17 闪退修复）
    this._winLo = 0; this._winHi = -1; this._winActive = false; this._winRaf = 0;
    this._zoomBand = 0; this._lastZoomSave = 0;
    this._bind();
  }

  /* ----- 文档/页面 ----- */
  setDocument(doc, pages) {
    this._inkPlane?.remove();
    this._inkPlane=document.createElement('div');
    this._inkPlane.style.cssText='position:absolute;inset:0;pointer-events:none;overflow:hidden';
    this.stage.after(this._inkPlane);
    if(!this._inkResize && typeof ResizeObserver!=='undefined'){
      this._inkResize=new ResizeObserver(()=>this._updatePageWindow());
      this._inkResize.observe(this.wrap);
    }
    this._flushSave(); // 切文档前把上一文档积压的存盘冲刷掉（v1.8.20 节流配套）
    this.doc = doc; this.pages = pages;
    this._winActive = false; // 建页循环先全量渲染，窗口化在 fitToWidth 后才激活（防旧窗口范围误伤新文档）
    this.history = []; this.redoStack = []; this._histBytes = 0; this._redoBytes = 0;
    this.selection = null; this.blockSel = null; this.blockDrag = null;
    this._cancelFling();
    if (this.reboundAnim) { cancelAnimationFrame(this.reboundAnim); this.reboundAnim = null; }
    this.stage.innerHTML = '';
    this.pageEls = []; this.svgEls = []; this.blockEls = [];
    const size = PAGE_SIZES[doc.pageSize] || PAGE_SIZES.A4;
    this.pageW = size.w; this.pageH = size.h;
    // 每页独立尺寸：PDF 页按原文件页尺寸，其余按文档纸张；pageTops 为各页在舞台中的顶偏移
    this.pageSizes = pages.map(page => page.pw2
      ? { w: page.pw2, h: page.ph2 } /* 扩页（v1.8.24）：扩展尺寸优先于一切原尺寸 */
      : page.imgSrc
      ? { w: page.imgW || size.w, h: page.imgH || size.h }
      : page.mdText
        ? { w: page.mdPw || size.w, h: page.mdPh || size.h }
        : (doc.kind === 'pdf' && page.pdfW)
          ? { w: page.pdfW, h: page.pdfH }
          : (doc.kind === 'md' || doc.kind === 'docx') ? { w: page.mdW || 794, h: page.mdH || 1123 } : { w: size.w, h: size.h });
    this.pageTops = [];
    { let acc = 0; for (const s of this.pageSizes) { this.pageTops.push(acc); acc += s.h + 3; } }
    this.maxW = Math.max(...this.pageSizes.map(s => s.w), size.w);
    this._suspended = new Set(); this._pageDirty = new Set();
    this._winLo = 0; this._winHi = -1; this._winActive = true; this._pdfFirst = this._pdfLast = -1; this._zoomBand = 0; this._lastZoomSave = 0;
    const frag = document.createDocumentFragment();
    pages.forEach((page, i) => {
      const ps = this.pageSizes[i];
      const el = document.createElement('div');
      el.className = 'page';
      el.style.width = ps.w + 'px'; el.style.height = ps.h + 'px';
      el.style.marginTop = i === 0 ? '0' : '3px';
      const paper = document.createElement('div');
      paper.className = 'paper';
      paper.innerHTML = paperBackground(page.template, page.spacing, ps.w, ps.h, page.cornell, page);
      const pdfLayer = document.createElement('div');
      pdfLayer.className = 'pdf-layer';
      if ((page.ox || page.oy) && (page.mdText || doc.kind === 'md' || doc.kind === 'docx')) {
        /* 扩页 MD 类页面：正文层整体偏移（图片页已并入图层栈，PDF 在贴图处偏移，不走这里防双重偏移） */
        pdfLayer.style.transform = 'translate(' + (page.ox || 0) + 'px,' + (page.oy || 0) + 'px)';
      }
      const blocks = document.createElement('div');
      blocks.className = 'blocks';
      const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
      svg.setAttribute('class', 'ink');
      svg.setAttribute('preserveAspectRatio','none');
      svg.style.cssText='position:absolute;inset:0;width:100%;height:100%;overflow:hidden;pointer-events:none';
      el.appendChild(paper); el.appendChild(pdfLayer); el.appendChild(blocks); 
      frag.appendChild(el);
      this.pageEls.push(el); this.svgEls.push(svg); this.blockEls.push(blocks);
      this._suspended.add(i);
    });
    this.stage.appendChild(frag);
    this.contentW = this.maxW;
    this.contentH = pages.length ? this.pageTops[pages.length - 1] + this.pageSizes[pages.length - 1].h : 0;
    this.stage.style.width = this.contentW + 'px';
    this.stage.style.height = this.contentH + 'px';
    this.fitToWidth();
    this._updatePageWindow();
    this._emitHistory(); this._emitPage();
  }
  renderPage(i,coverage=null) {
    const svg = this.svgEls[i]; if (!svg) return;
    /* 笔迹窗口化（v1.8.17）：可视带外的页不渲染 SVG 笔迹（数据在 strokes 里，
       入窗时补渲），避免整本笔迹在高缩放下全量栅格化、部分机型内存爆掉闪退；
       v1.8.247：若外部改动页高（如 MD 图片异步加载）导致窗口陈旧，先刷新窗口再判挂起 */
    if (this._winActive && (i < this._winLo || i > this._winHi) && !this._inWinUpdate) {
      this._updatePageWindow();
    }
    if (this._winActive && (i < this._winLo || i > this._winHi)) {
      this._pageDirty.add(i);
      if (!this._suspended.has(i)) { svg.innerHTML = ''; this._suspended.add(i); }
    } else {
      this._pageDirty.delete(i);
      this._suspended.delete(i);
      /* 图层栈渲染（v1.8.180）：按 page.layers 从底到顶依次渲染各纹样层/康奈尔层（含局部擦除蒙版）与每层手写笔迹 */
      const page = this.pages[i];
      const ps = this.pageSizes[i];
      const ls = ensurePageLayers(page);
      const defInk = pageDefaultInkId(page);
      const sts = page.strokes || [];
      let out = '';
      for (const L of ls) {
        if (L.kind === 'base' || L.visible === false) continue;
        const pat = renderLayerPatternSvg(L, page, ps.w, ps.h, false);
        let hlU = '', pens = '', hlO = '';
        const fine=fineInkBatch(this.scale*(window.devicePixelRatio||1),coverage);
        for (const st of sts) {
          if ((st.layerId || defInk) !== L.id) continue;
          if(fine.add(st))continue;
          pens+=fine.drain();
          if (st.tool === 'fill' && st.rect) {
            if ((st.opacity != null ? st.opacity : 0.34) >= 0.9) pens += fillStrokeSvg(st);
            else hlU += fillStrokeSvg(st);
          } else if (st.tool === 'highlighter') {
            hlU += strokeSvgHlUnder(st);
            hlO += strokeSvgHlOver(st);
          } else {
            pens += strokeSvg(st);
          }
        }
        pens+=fine.drain();
        out += `<g data-layer="${L.id}">${pat}${hlU}${pens}${hlO}</g>`;
      }
      svg.innerHTML = out;
      if(!coverage && !this.ink && sts.some(st=>st.tool==='pen' && (st.width*this.scale*(window.devicePixelRatio||1)<2||st.width<.2)))
        this._scheduleCoverage();
    }
    if(!coverage)this.renderBlocks(i);
    if (this.selection && this.selection.page === i) this._drawSelBox();
  }
  _scheduleCoverage() {
    if (!this._winActive) return;
    clearTimeout(this._coverageTimer);
    this._coverageTimer=setTimeout(()=>{
      if(this.ink || this._fling || this.selection || this._nativeDownUntil>performance.now())return;
      const budget={left:180000};
      const px=this.scale*(window.devicePixelRatio||1);
      for(let i=this._winLo;i<=this._winHi;i++){
        const svg=this.svgEls[i], page=this.pages[i];
        if(!svg||!page||this._suspended.has(i))continue;
        if(svg.querySelector('[data-fine]') || page.strokes?.some(st=>st.tool==='pen' && (st.width*px<2||st.width<.2)))
          this.renderPage(i,budget);
      }
    },180);
  }
  refreshTheme() {
    if (!this.pages || !this.pages.length) return;
    this.pages.forEach((p, i) => {
      const el = this.pageEls[i], ps = this.pageSizes[i];
      if (el && ps) {
        const paper = el.querySelector('.paper');
        if (paper) paper.innerHTML = paperBackground(p.template, p.spacing, ps.w, ps.h, p.cornell, p);
      }
      for (const st of (p.strokes || [])) delete st._svg;
      this.renderPage(i);
    });
  }
  /* 可视带 = 视口上下各留一屏；带内页恢复笔迹，带外页挂起（只清 SVG 笔迹，块层不动） */
  // Monotone page edges / centres, including mixed sizes and expanded pages.
  _pageBound(y, fraction, strict = false) {
    let lo = 0, hi = this.pageTops.length;
    while (lo < hi) {
      const mid = (lo + hi) >>> 1;
      const value = this.pageTops[mid] + fraction * this.pageSizes[mid].h;
      if (value < y || (strict && value === y)) lo = mid + 1;
      else hi = mid;
    }
    return lo;
  }
  // Page-space paths, viewport-sized SVG. Keep ink outside the CSS-scaled paper.
  _syncInkPlane(r) {
    if(!this._inkPlane || !r.width || !r.height || !(this.scale>0))return;
    const z=this.scale,w=r.width,h=r.height;
    for(let i=this._winLo;i<=this._winHi;i++){
      const svg=this.svgEls[i],ps=this.pageSizes[i];
      if(!svg||!ps)continue;
      const x=this.tx+this._pageLeft(i)*z,y=this.ty+this.pageTops[i]*z;
      const right=w-x-ps.w*z,bottom=h-y-ps.h*z;
      const box=[-x/z,-y/z,w/z,h/z].join(' ');
      if(svg.getAttribute('viewBox')!==box)svg.setAttribute('viewBox',box);
      const clip='inset('+[y,right,bottom,x].map(v=>Math.max(0,v)+'px').join(' ')+')';
      if(svg._inkClip!==clip){svg.style.clipPath=clip;svg._inkClip=clip;}
      if(svg.parentNode!==this._inkPlane)this._inkPlane.appendChild(svg);
    }
  }
  _inkPageRect(i,wr) {
    if(!this._inkPlane)return this.svgEls[i]?.getBoundingClientRect();
    const p=this.pageSizes[i],z=this.scale;
    if(!p)return null;
    return {left:wr.left+this.tx+this._pageLeft(i)*z,top:wr.top+this.ty+this.pageTops[i]*z,
      width:p.w*z,height:p.h*z};
  }
  _updatePageWindow() {
    if (!this._winActive || !this.pages.length) return;
    const r = this.wrap.getBoundingClientRect();
    if (!r.height || !this.scale) return;
    const top = (-this.ty) / this.scale, bot = (r.height - this.ty) / this.scale;
    if (this.doc?.kind === 'pdf' && this.cb.onPdfRange) {
      const first = this._pageBound(top,1), last = this._pageBound(bot,0,true)-1;
      if (first !== this._pdfFirst || last !== this._pdfLast) {
        this._pdfFirst = first; this._pdfLast = last;
        this.cb.onPdfRange(this.curPage);
      }
    }
    const mTop = top - (bot - top), mBot = bot + (bot - top);
    let lo = Math.min(this.pages.length-1, this._pageBound(mTop, 1));
    let hi = Math.max(0, this._pageBound(mBot, 0, true)-1);
    if (hi < lo) { lo = hi = this.curPage; }
    if (lo !== this._winLo || hi !== this._winHi) {
      const prevLo = this._winLo, prevHi = this._winHi;
      this._winLo = lo; this._winHi = hi;
      this._inWinUpdate = true;
      try {
        for (let i = prevLo; i <= prevHi; i++) {
          if (i < lo || i > hi) {
            const svg = this.svgEls[i]; if (svg) {svg.innerHTML = '';svg.remove();}
            this._suspended.add(i);
          }
        }
        for (let i = lo; i <= hi; i++) {
          if (this._suspended.has(i) || this._pageDirty.has(i)) this.renderPage(i);
        }
      } finally { this._inWinUpdate = false; }
    }
    this._syncInkPlane(r);
    this._noteZoomState();
  }
  /* 诊断（约定：修 bug 带数据）：缩放现场进 Page probe；节流持久化，
     闪退后重启可在诊断里回读死亡现场；scale 跨 3/5/8 时记一条面包屑 */
  _noteZoomState(phase) {
    try {
      if (phase) this._zoomPhase = phase;
      const band = this.scale >= 8 ? 8 : this.scale >= 5 ? 5 : this.scale >= 3 ? 3 : 0;
      const now = Date.now();
      if (!phase && band === this._zoomBand && now - this._lastZoomSave <= 2000) return;
      let strokes = 0, pts = 0;
      for (const p of this.pages) { const ss = p.strokes || []; strokes += ss.length; for (const s of ss) pts += (s.pts ? s.pts.length : 0); }
      const rendered = this.pages.length - this._suspended.size;
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      window.__zoomQ = 'scale ' + this.scale.toFixed(2) + ' · pages rendered ' + rendered + '/' + this.pages.length + ' · strokes ' + strokes + ' · pts ' + pts + ' · stage ' + Math.round(this.contentW) + 'x' + Math.round(this.contentH) + ' · rasterScale ' + (this.scale * dpr).toFixed(1) + ' · live ' + (this._ovOff ? 'svg' : 'ov') + ' · hist ' + Math.round((this._histBytes || 0) / 1048576) + '/' + Math.round((this._redoBytes || 0) / 1048576) + 'MB';
      if (phase || band !== this._zoomBand || now - this._lastZoomSave > 2000) { this._lastZoomSave = now; try { localStorage.setItem('notes.zoomstate', JSON.stringify({ t: now, scale: +this.scale.toFixed(2), page: this.curPage + 1, strokes, pts, rendered, pages: this.pages.length, ph: this._zoomPhase || '', live: this._ovOff ? 'svg' : 'ov' })); } catch (e) {} }
      if (band > this._zoomBand && typeof pushErr === 'function') pushErr('zoom', 'scale band ' + band + ' crossed', 'scale ' + this.scale.toFixed(2) + ' strokes ' + strokes + ' pts ' + pts + ' rendered ' + rendered + '/' + this.pages.length + ' stage ' + Math.round(this.contentW) + 'x' + Math.round(this.contentH));
      this._zoomBand = band;
    } catch (e) {}
  }
  /* 块层渲染（图片块）：位于纸面与笔迹之间；平时无壳，选中时才显示边框与缩放手柄 */
  renderBlocks(i) {
    const layer = this.blockEls[i]; if (!layer) return;
    const page = this.pages[i];
    const blocks = (page.blocks || []).filter(b => isBlockLayerVisible(page, b));
    const oldByBid = new Map();
    for (const child of [...layer.children]) if (child.dataset && child.dataset.bid) oldByBid.set(child.dataset.bid, child);
    const fresh = [];
    const nodes = blocks.map(b => {
      const sel = this.blockSel && this.blockSel.page === i && this.blockSel.id === b.id;
      const sig = b.type === 'text' ? 'text|' + b.text + '|' + Math.round(b.w)
        : b.type === 'latex' ? 'latex|' + b.tex + '|' + b.natW + 'x' + b.natH
        : b.type === 'tab' ? 'tab1|' + (b.c || '') + '|' + b.name + '|' + Math.round(b.w) + 'x' + Math.round(b.h) + (b.paper ? '|P' + (b.paperStrokes || []).length + ':' + (b._pv || 0) : '|c')
        : b.type === 'check' ? 'check|' + (b.on ? 1 : 0) + '|' + Math.round(b.w) + 'x' + Math.round(b.h)
        : b.type === 'star' ? 'star|' + (b.on ? 1 : 0) + '|' + Math.round(b.w) + 'x' + Math.round(b.h)
        : b.type === 'graph' ? 'graph|' + (b.expr || '') + '|' + JSON.stringify(b.exprs || []) + '|' + JSON.stringify(b.params || {}) + '|' + (b.view || 10) + '|' + (Math.round((b.cx || 0) * 100) / 100) + ',' + (Math.round((b.cy || 0) * 100) / 100) + '|' + Math.round(b.w) + 'x' + Math.round(b.h)
        : b.type === 'link' ? 'link|' + b.tk + '|' + (b.tid || '') + '|' + (b.url || '') + '|' + (b.label || '') + '|' + Math.round(b.w) + 'x' + Math.round(b.h)
        : b.type === 'group' ? 'group|' + JSON.stringify(b.items || []) + '|' + Math.round(b.w)
        : b.type === 'shape' ? 'shape|' + (b.shape || 'rect') + '|' + (b.color || '') + '|' + (b.fill || '') + '|' + (b.sw || 2) + '|' + (b.flip ? 1 : 0) + '|' + Math.round(b.w) + 'x' + Math.round(b.h)
        : 'image|' + (b.src || '');
      const old = oldByBid.get(b.id);
      if (old && old.dataset.sig === sig) {
        oldByBid.delete(b.id);
        old.className = 'block type-' + (b.type || 'image') + (sel ? ' sel' : '');
        old.style.left = b.x + 'px'; old.style.top = b.y + 'px';
        old.style.width = b.w + 'px'; old.style.height = b.h + 'px';
        const hd = old.querySelector('.block-handle');
        if (sel && !hd) old.insertAdjacentHTML('beforeend', '<div class="block-handle"></div>');
        if (!sel && hd) hd.remove();
        if (b.type === 'latex') {
          const ts = old.querySelector('.tex-scale');
          if (ts) ts.style.transform = `scale(${b.natW ? b.w / b.natW : 1})`;
        }
        return old;
      }
      let inner;
      if (b.type === 'latex') {
        const k = b.natW ? b.w / b.natW : 1;
        inner = `<div class="tex-scale" style="width:${b.natW || b.w}px;height:${b.natH || b.h}px;transform:scale(${k})"><div class="block-tex" data-bid="${b.id}"></div></div>`;
      } else if (b.type === 'tab') {
        /* v0.94.0：圆头改用 SVG 真圆弧（arc 命令），不再多边形拟合；文字层与底图分离便于量宽自适应 */
        const notch = Math.max(3, b.h * 0.55), rr = b.h / 2;
        const esc = String(b.name || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
        /* v1.8.15（Wind 定）：便签印章不用渐变，改对应纯色——按 b.c 取 RAIL_GRAD 的饱和站 g[2]
           （与签的存储 hex 同源）；取不到色卡时回退存量 hex 平涂。v1.6.3 的三站渐变废止 */
        const tg = (window.RAIL_GRAD && b.c && window.RAIL_GRAD[b.c]) || null;
        const fillRef = tg ? tg[2] : b.hex;
        if (b.paper) {
          /* 便签纸（v1.8.24，Wind 点单）：印章便签展开成的可书写纸面。纸面笔迹存 b.paperStrokes
             （坐标相对块原点），渲染在 .bp-ink 里，随块拖动而动；收起回胶囊时数据保留 */
          const pink = (b.paperStrokes || []).map(strokeSvg).join('');
          inner = `<div class="block-paper" style="--pc:${fillRef}"><div class="bp-head"><span class="bp-dot"></span><span class="bp-name">${esc}</span><button class="bp-collapse" data-paper-collapse="${b.id}" title="Collapse"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"><path d="m6 15 6-6 6 6"/></svg></button></div><svg class="bp-ink" viewBox="0 0 ${b.w} ${b.h}">${pink}</svg></div>`;
        } else {
          /* v1.8.25（Wind 点单）：圆头端延长成椭圆头（rx = rr + 10），头内嵌白色圆形按钮，
             点它直接展开为便签纸，不必先选中再开块扇 */
          const rx = rr + 10, bd = Math.max(16, Math.round(b.h * 0.64));
          inner = `<svg class="block-tab-bg" viewBox="0 0 ${b.w} ${b.h}" width="100%" height="100%" preserveAspectRatio="none"><path d="M ${rx} 0 A ${rx} ${rr} 0 0 0 ${rx} ${b.h} L ${b.w} ${b.h} L ${b.w - notch} ${rr} L ${b.w} 0 Z" fill="${fillRef}"/></svg><div class="block-tab" style="font-size:${(b.h * 0.58).toFixed(1)}px"><span style="padding-left:${(rx + 8).toFixed(1)}px">${esc}</span></div><button class="tab-expand" data-paper-expand="${b.id}" title="Expand to note paper" style="left:${Math.round(rx * 0.5 - bd / 2)}px;width:${bd}px;height:${bd}px;color:${fillRef}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 4H4v5M15 4h5v5M9 20H4v-5M15 20h5v-5"/></svg></button>`;
        }
      } else if (b.type === 'check') {
        /* 复选框块（v0.94.0）：灰色粗边圆角方框 + 对勾（未勾灰、勾选绿），矢量绘制 */
        const sw = Math.max(2, b.h * 0.09), rx = b.h * 0.22;
        inner = `<svg class="block-check" viewBox="0 0 ${b.w} ${b.h}" width="100%" height="100%"><rect x="${(sw / 2 + 0.5).toFixed(1)}" y="${(sw / 2 + 0.5).toFixed(1)}" width="${(b.w - sw - 1).toFixed(1)}" height="${(b.h - sw - 1).toFixed(1)}" rx="${rx.toFixed(1)}" fill="rgba(255,255,255,.7)" stroke="${b.on ? '#1c1917' : '#a8a29e'}" stroke-width="${sw.toFixed(1)}"/><path d="M ${(b.w * 0.30).toFixed(1)} ${(b.h * 0.53).toFixed(1)} L ${(b.w * 0.45).toFixed(1)} ${(b.h * 0.67).toFixed(1)} L ${(b.w * 0.71).toFixed(1)} ${(b.h * 0.35).toFixed(1)}" fill="none" stroke="${b.on ? '#16a34a' : '#a8a29e'}" stroke-width="${Math.max(2.2, b.h * 0.11).toFixed(1)}" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
      } else if (b.type === 'star') {
        /* 星星块（v1.0.0）：标准五角星（内/外半径比 0.382），粗边圆角；未激活灰边浅底、激活黑边黄填充 */
        const sw = Math.max(1.8, b.h * 0.07), ccx = b.w / 2, ccy = b.h / 2, Ro = Math.min(b.w, b.h) / 2 - sw * 0.75, Ri = Ro * 0.382;
        let pts = '';
        for (let k = 0; k < 10; k++) { const a = (-90 + k * 36) * Math.PI / 180, r = k % 2 ? Ri : Ro; pts += (ccx + r * Math.cos(a)).toFixed(1) + ',' + (ccy + r * Math.sin(a)).toFixed(1) + ' '; }
        inner = `<svg class="block-star" viewBox="0 0 ${b.w} ${b.h}" width="100%" height="100%"><polygon points="${pts}" fill="${b.on ? '#facc15' : 'rgba(255,255,255,.7)'}" stroke="${b.on ? '#1c1917' : '#a8a29e'}" stroke-width="${sw.toFixed(1)}" stroke-linejoin="round"/></svg>`;
      } else if (b.type === 'graph') {
        inner = `<div class="block-graph-slot" data-bid="${b.id}" style="width:100%;height:100%"></div>`;
      } else if (b.type === 'text') {
        inner = `<div class="block-text" data-bid="${b.id}"><div class="block-txt"></div></div>`;
      } else if (b.type === 'link') {
        inner = `<div class="block-link" data-bid="${b.id}"><button class="block-link-hit" data-link-open="${b.id}" type="button"></button></div>`;
      } else if (b.type === 'group') {
        inner = `<div class="block-group" data-bid="${b.id}"></div>`;
      } else if (b.type === 'shape') {
        const sk = b.shape || 'rect', sw = Math.max(1, Number(b.sw) || 2), pad = sw / 2 + 1;
        const sc = b.color || (sk === 'mask' ? 'none' : (_isTermSkin() ? '#e2e8f0' : '#1c1917'));
        const fl = b.fill != null ? b.fill : (sk === 'mask' ? paperBaseColor(page) : 'none');
        let shp = '';
        if (sk === 'rect') {
          shp = `<rect x="${pad.toFixed(1)}" y="${pad.toFixed(1)}" width="${Math.max(2, b.w - pad * 2).toFixed(1)}" height="${Math.max(2, b.h - pad * 2).toFixed(1)}" rx="2" fill="${fl}" stroke="${sc}" stroke-width="${sw}"/>`;
        } else if (sk === 'mask') {
          const msw = sc && sc !== 'none' ? sw : 0;
          shp = `<rect x="${(msw / 2).toFixed(1)}" y="${(msw / 2).toFixed(1)}" width="${Math.max(2, b.w - msw).toFixed(1)}" height="${Math.max(2, b.h - msw).toFixed(1)}" fill="${fl}" stroke="${sc}" stroke-width="${msw}"/>`;
        } else if (sk === 'ellipse') {
          shp = `<ellipse cx="${(b.w / 2).toFixed(1)}" cy="${(b.h / 2).toFixed(1)}" rx="${Math.max(1, b.w / 2 - pad).toFixed(1)}" ry="${Math.max(1, b.h / 2 - pad).toFixed(1)}" fill="${fl}" stroke="${sc}" stroke-width="${sw}"/>`;
        } else if (sk === 'line' || sk === 'arrow') {
          let x1, y1, x2, y2;
          if (b.w >= b.h * 2.4) { x1 = pad; y1 = b.h / 2; x2 = b.w - pad; y2 = b.h / 2; }
          else if (b.h >= b.w * 2.4) { x1 = b.w / 2; y1 = pad; x2 = b.w / 2; y2 = b.h - pad; }
          else if (b.flip) { x1 = pad; y1 = b.h - pad; x2 = b.w - pad; y2 = pad; }
          else { x1 = pad; y1 = pad; x2 = b.w - pad; y2 = b.h - pad; }
          if (sk === 'arrow') {
            const ang = Math.atan2(y2 - y1, x2 - x1), hl = Math.min(18, Math.max(9, sw * 4.2));
            const ax1 = x2 - hl * Math.cos(ang - 0.45), ay1 = y2 - hl * Math.sin(ang - 0.45);
            const ax2 = x2 - hl * Math.cos(ang + 0.45), ay2 = y2 - hl * Math.sin(ang + 0.45);
            const ex = x2 - hl * 0.55 * Math.cos(ang), ey = y2 - hl * 0.55 * Math.sin(ang);
            shp = `<line x1="${x1.toFixed(1)}" y1="${y1.toFixed(1)}" x2="${ex.toFixed(1)}" y2="${ey.toFixed(1)}" stroke="${sc}" stroke-width="${sw}" stroke-linecap="round"/><polygon points="${x2.toFixed(1)},${y2.toFixed(1)} ${ax1.toFixed(1)},${ay1.toFixed(1)} ${ax2.toFixed(1)},${ay2.toFixed(1)}" fill="${sc}"/>`;
          } else {
            shp = `<line x1="${x1.toFixed(1)}" y1="${y1.toFixed(1)}" x2="${x2.toFixed(1)}" y2="${y2.toFixed(1)}" stroke="${sc}" stroke-width="${sw}" stroke-linecap="round"/>`;
          }
        }
        inner = `<svg class="block-shape" viewBox="0 0 ${b.w} ${b.h}" width="100%" height="100%">${shp}</svg>`;
      } else {
        inner = `<img src="${b.src}" draggable="false" alt="">`;
      }
      const el = document.createElement('div');
      el.className = 'block type-' + (b.type || 'image') + (sel ? ' sel' : '');
      el.dataset.bid = b.id; el.dataset.sig = sig;
      el.style.cssText = `left:${b.x}px;top:${b.y}px;width:${b.w}px;height:${b.h}px`;
      el.innerHTML = inner + (sel ? '<div class="block-handle"></div>' : '');
      fresh.push(b.id);
      return el;
    });
    layer.replaceChildren(...nodes);
    if (this.cb.onBlocksRendered) this.cb.onBlocksRendered(i, layer, fresh.length ? new Set(fresh) : null);
  }

  _blockAt(pageIdx, x, y) {
    const blocks = (this.pages[pageIdx] && this.pages[pageIdx].blocks) || [];
    for (let k = blocks.length - 1; k >= 0; k--) {
      const b = blocks[k];
      if (!isBlockLayerVisible(this.pages[pageIdx], b)) continue;
      if (x >= b.x && x <= b.x + b.w && y >= b.y && y <= b.y + b.h) return b;
    }
    return null;
  }
  _setBlockSel(sel) {
    const old = this.blockSel;
    this.blockSel = sel;
    if (old) this.renderBlocks(old.page);
    if (sel) this.renderBlocks(sel.page);
    if (this.cb.onBlockSel) this.cb.onBlockSel(!!sel);
  }
  /* 通用插块：给定尺寸与类型字段，落在当前视口中心并选中 */
  insertBlock(fields) {
    const i = this.curPage, page = this.pages[i];
    if (!page.blocks) page.blocks = [];
    const r = this.wrap.getBoundingClientRect();
    const ps = this.pageSizes[i];
    const cx = (r.width / 2 - this.tx) / this.scale - this._pageLeft(i);
    const cy = (r.height / 2 - this.ty) / this.scale - this.pageTops[i];
    const actL = pageActiveLayer(page);
    const defLid = (actL && actL.kind === 'ink') ? actL.id : pageDefaultInkId(page);
    const b = { id: 'b' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6),
                layerId: fields.layerId || defLid,
                x: clamp(cx - fields.w / 2, 0, Math.max(0, ps.w - fields.w)),
                y: clamp(cy - fields.h / 2, 0, Math.max(0, ps.h - fields.h)), ...fields };
    const before = this._snap(i);
    page.blocks.push(b);
    this._commit(i, before, this._snap(i));
    this._setBlockSel({ page: i, id: b.id });
    return b;
  }
  /* 定点插块（v0.92.0）：在指定页的指定中心点插块，不自动选中——供 Tab 章按落点创建标签块 */
  insertBlockAt(pageIdx, cx, cy, fields) {
    const page = this.pages[pageIdx]; if (!page) return null;
    if (!page.blocks) page.blocks = [];
    const ps = this.pageSizes[pageIdx];
    const actL = pageActiveLayer(page);
    const defLid = (actL && actL.kind === 'ink') ? actL.id : pageDefaultInkId(page);
    const b = { id: 'b' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6),
                layerId: fields.layerId || defLid,
                x: clamp(cx - fields.w / 2, 0, Math.max(0, ps.w - fields.w)),
                y: clamp(cy - fields.h / 2, 0, Math.max(0, ps.h - fields.h)), ...fields };
    const before = this._snap(pageIdx);
    page.blocks.push(b);
    this._commit(pageIdx, before, this._snap(pageIdx));
    this.renderBlocks(pageIdx);
    return b;
  }
  /* 改块字段（如公式内容、函数系数）：重渲并存盘，可选记历史 */
  mutateBlock(i, id, fn, commit) {
    const page = this.pages[i]; if (!page) return;
    const b = (page.blocks || []).find(x => x.id === id); if (!b) return;
    const before = commit ? this._snap(i) : null;
    fn(b);
    this.renderBlocks(i);
    if (commit) this._commit(i, before, this._snap(i)); else this._save(i);
  }
  /* 插入图片块：按原图比例缩放到页宽 70% / 页高 60% 内，落在当前视口中心 */
  insertImageBlock(src, natW, natH) {
    const i = this.curPage;
    const ps = this.pageSizes[i];
    let w = Math.min(natW, ps.w * 0.7), h = w * natH / natW;
    if (h > ps.h * 0.6) { h = ps.h * 0.6; w = h * natW / natH; }
    return this.insertBlock({ type: 'image', src, w, h });
  }
  deleteSelectedBlock() {
    if (!this.blockSel) return;
    const i = this.blockSel.page, page = this.pages[i];
    const before = this._snap(i);
    page.blocks = (page.blocks || []).filter(b => b.id !== this.blockSel.id);
    this.blockSel = null;
    this._commit(i, before, this._snap(i));
    this.renderBlocks(i);
    if (this.cb.onBlockSel) this.cb.onBlockSel(false);
  }
  duplicateSelectedBlock() {
    if (!this.blockSel) return;
    const i = this.blockSel.page, page = this.pages[i];
    const src = (page.blocks || []).find(b => b.id === this.blockSel.id);
    if (!src) return;
    const before = this._snap(i);
    const ps = this.pageSizes[i];
    const c = { ...src, id: 'b' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6),
                x: clamp(src.x + 18, 0, ps.w - src.w), y: clamp(src.y + 18, 0, ps.h - src.h) };
    page.blocks.push(c);
    this._commit(i, before, this._snap(i));
    this._setBlockSel({ page: i, id: c.id });
  }
  refreshPaper(i) {
    const paper = this.pageEls[i].querySelector('.paper');
    const ps = this.pageSizes[i];
    paper.innerHTML = paperBackground(this.pages[i].template, this.pages[i].spacing, ps.w, ps.h, this.pages[i].cornell, this.pages[i]);
    this.renderPage(i);
  }
  _pageLeft(i) { return (this.contentW - this.pageSizes[i].w) / 2; }
  fitToWidth() {
    const r = this.wrap.getBoundingClientRect();
    // 舞台还被隐藏着就打开文档时（如从浏览器/B站外壳切回来），量到的尺寸是 0，
    // 按它算比例会掉到 5%、中心落在灰区。等布局恢复后重试几次再放弃。
    if (r.width < 50 || r.height < 50) {
      this._fitTries = (this._fitTries || 0) + 1;
      if (this._fitTries <= 8) requestAnimationFrame(() => this.fitToWidth());
      return;
    }
    this._fitTries = 0;
    // 最小缩放 25%（个别超宽页装不下时才允许更小，保证整页能 fits）
    this.minScale = Math.min(0.25, (r.width - 24) / this.maxW, (r.height - 24) / this.pageSizes[0].h);
    this.scale = clamp((r.width - 32) / this.maxW, 0.05, 2);
    this.tx = (r.width - this.maxW * this.scale) / 2;
    this.ty = 14;
    this.applyTransform();
  }
  applyTransform() {
    // 平移范围（v0.68.0，Wind 2026-11-09）：画布外灰区每侧大于一屏——余量取
    // 视口宽/高的 1.25 倍，画布可以整幅拖出屏幕外再多出一截；无回弹（见 _up
    // 捏合结束与 _clampPan）。找不回画布时用标准视图/缩放钮复位。
    const pr0 = this._panRange();
    if (pr0) { this.tx = clamp(this.tx, pr0.minTx, pr0.maxTx); this.ty = clamp(this.ty, pr0.minTy, pr0.maxTy); }
    this.stage.style.transform = `translate(${this.tx}px, ${this.ty}px) scale(${this.scale})`;
    if(this._coverageScale!==this.scale){this._coverageScale=this.scale;this._scheduleCoverage();}
    /* 直线样式待确认时（v1.1.1，Wind 定）：拖动/放缩屏幕即自动采用当前样式 */
    if (this.lineWork) { const lw = this.lineWork; if (Math.abs(this.tx - lw.vtx) > 0.6 || Math.abs(this.ty - lw.vty) > 0.6 || Math.abs(this.scale - lw.vs) > 0.002) this.lineConfirm(); }
    if (this.ink && this.ink._chunkDs) this._liveRepaint();
    if (this.cb.onZoom) this.cb.onZoom(Math.round(this.scale * 100));
    // 当前页：中心最近
    const r = this.wrap.getBoundingClientRect();
    this._syncInkPlane(r);
    const cy = (r.height / 2 - this.ty) / this.scale;
    let best = Math.max(0, Math.min(this.pages.length - 1, this._pageBound(cy, 0.5)));
    const distance = i => Math.abs(this.pageTops[i] + this.pageSizes[i].h / 2 - cy);
    if (best > 0 && distance(best-1) <= distance(best)) best--;
    if (best !== this.curPage) { this.curPage = best; this._emitPage(); }
    if (this._winActive && !this._winRaf) { this._winRaf = requestAnimationFrame(() => { this._winRaf = 0; this._updatePageWindow(); }); }
    if (window.__onCanvasTransform) window.__onCanvasTransform();
    if (window.__syncNativeInk) window.__syncNativeInk();
  }
  scrollToPage(i) {
    const r = this.wrap.getBoundingClientRect();
    this.ty = 14 - this.pageTops[i] * this.scale;
    this.tx = (r.width - this.maxW * this.scale) / 2;
    this.applyTransform();
  }
  _emitPage() { if (this.cb.onPage) this.cb.onPage(this.curPage, this.pages.length); }
  _emitHistory() { if (this.cb.onHistory) this.cb.onHistory(this.history.length > 0, this.redoStack.length > 0); }

  /* ----- 坐标 ----- */
  _wrapPos(e) { const r = this.wrap.getBoundingClientRect(); return { x: e.clientX - r.left, y: e.clientY - r.top }; }
  _pagePos(e) {
    const p = this._wrapPos(e);
    const sx = (p.x - this.tx) / this.scale, sy = (p.y - this.ty) / this.scale;
    return this._pageAtStage(sx, sy);
  }
  _pageAtStage(sx, sy) {
    /* 两遍命中：先按页面真身（零扩张）找——原先只有 ±14 扩张一遍，前一页的
       扩张区会先抢走后一页顶部约 11 单位的一条，落点被钳到前一页底边，
       表现为「每页 PDF 顶部一条写不上」（Wind 2026-11-02 实测，Ink log 实证
       落笔坐标本身没问题、是页归属被抢）。真身都没命中（页缝/页外）才用
       扩张容差兜底。 */
    for (let pass = 0; pass < 2; pass++) {
      const m = pass === 0 ? 0 : 14;
      for (let i = 0; i < this.pages.length; i++) {
        const top = this.pageTops[i], ps = this.pageSizes[i], left = this._pageLeft(i);
        if (sy >= top - m && sy <= top + ps.h + m && sx >= left - m && sx <= left + ps.w + m) {
          return { page: i, x: clamp(sx - left, 0, ps.w), y: clamp(sy - top, 0, ps.h) };
        }
      }
    }
    return null;
  }

  /* ----- 历史 ----- */
  // Conservative UTF-16 payload estimate. Never count JS string length as measured heap.
  _entryBytes(h) { return 2 * ((h?.before?.length || 0) + (h?.after?.length || 0)); }
  _trimHistory(stack, key) {
    while (stack.length > 100 || (this[key] > 40 * 1024 * 1024 && stack.length > 1)) {
      this[key] = Math.max(0, this[key] - this._entryBytes(stack.shift()));
    }
  }
  _cleanStroke(st) {
    if (!st || (st._bb === undefined && st._svg === undefined)) return st;
    const { _bb, _svg, ...copy } = st;
    return copy;
  }
  // Keep only changed strokes and original positions. JSON freezes nd, gx and pressure values.
  _strokeRows(strokes, include) {
    const rows = [];
    strokes.forEach((st, i) => { if (include(st)) rows.push([i, this._cleanStroke(st)]); });
    return JSON.stringify(rows);
  }
  _selectedRows(i) {
    const ids = this.selection?.ids;
    return this._strokeRows(this.pages[i].strokes, st => ids?.has(st.id));
  }
  _added(i, added) {
    const at = this.pages[i].strokes.length - added.length;
    const data = JSON.stringify(added.map((st,k) => [at+k, this._cleanStroke(st)]));
    this._commit(i, '[]', data, true);
  }
  _eraseBefore(i) {
    const layer = pageActiveLayer(this.pages[i]);
    // Pattern erasure also mutates the layer mask. Preserve it via the full editing snapshot.
    return layer && layer.kind !== 'ink' ? this._snap(i) : { originals: this.pages[i].strokes.slice() };
  }
  _inputBefore(i) {
    if (this.tool === 'eraserPartial' || this.tool === 'eraserStroke') return this._eraseBefore(i);
    if (this.tool === 'pen' || this.tool === 'highlighter') return this.pages[i].strokes.length;
    return this._snap(i);
  }
  _finishErase(i, before) {
    if (!before.originals) return this._commit(i, before, this._snap(i));
    // Eraser keeps untouched objects by identity and replaces cut strokes with new objects.
    const now = this.pages[i].strokes, oldSet = new Set(before.originals), newSet = new Set(now);
    this._commit(i, this._strokeRows(before.originals, s => !newSet.has(s)),
      this._strokeRows(now, s => !oldSet.has(s)), true);
  }
  _restoreHistory(h, redo) {
    const page = this.pages[h.page];
    if (!page || (h.pageId && page.id !== h.pageId)) return false;
    const target = redo ? h.after : h.before;
    if (!h.delta) { this._applySnap(h.page, target); return true; }
    const remove = JSON.parse(redo ? h.before : h.after), insert = JSON.parse(target);
    const cut = new Set();
    for (const [at,st] of remove) {
      const actual = page.strokes[at];
      if (!actual || actual.id !== st.id) return false;
      cut.add(at);
    }
    const kept = page.strokes.filter((_,i) => !cut.has(i));
    const result = [];
    let j = 0;
    for (const [at,st] of insert) {
      while (result.length < at && j < kept.length) result.push(kept[j++]);
      if (result.length !== at) return false;
      result.push(st);
    }
    while (j < kept.length) result.push(kept[j++]);
    page.strokes = result;
    if (this.blockSel?.page === h.page) this.blockSel = null;
    this.renderPage(h.page);
    return true;
  }
  _commit(pageIdx, before, after, delta = false) {
    if (delta && before === after) return;
    const entry = { page: pageIdx, pageId:this.pages[pageIdx].id, before, after, delta, ts: Date.now() };
    this.history.push(entry);
    this._histBytes = (this._histBytes || 0) + this._entryBytes(entry);
    this._trimHistory(this.history, '_histBytes');
    this.redoStack = []; this._redoBytes = 0;
    this._emitHistory();
    this._save(pageIdx);
  }
  // Queue by persistent page ID, never by its mutable index. One writer per page.
  _save(i) {
    const page = this.pages[i];
    if (!page || this._removedPages?.has(page)) return;
    const queue = this._pageWrites || (this._pageWrites = new Map());
    let job = queue.get(page.id);
    const now = Date.now();
    if (!job) {
      job = {rev:0, since:now, failures:0};
      queue.set(page.id, job);
    }
    Object.assign(job, {page, owner:this.doc, size:this.pageSizes[i]});
    job.rev++;
    if (job.flight) return;
    const last = this._lastWrite?.get(page) || 0;
    const wait = page.thumb ? Math.max(50, last + 2500 - now) : 50;
    this._scheduleWrite(job, Math.max(0, Math.min(wait, job.since + 8000 - now)));
  }
  _stopWriteTimer(job) {
    clearTimeout(job.timer);
    if (job.idle != null) { window.cancelIdleCallback(job.idle); job.idle = null; }
  }
  _scheduleWrite(job, ms) {
    this._stopWriteTimer(job);
    job.timer = setTimeout(() => {
      // Only regular thumbnail writes wait for idle. Explicit flushes bypass this wait.
      if (!job.failures && job.owner?.kind !== 'pdf' && window.requestIdleCallback && window.cancelIdleCallback) {
        job.idle = window.requestIdleCallback(() => { job.idle = null; this._writePage(job); }, {timeout:120});
      } else this._writePage(job);
    }, ms);
  }
  _writePage(job) {
    if (job.flight) return job.flight;
    this._stopWriteTimer(job);
    job.flight = this._drainPage(job).finally(() => { job.flight = null; });
    return job.flight;
  }
  async _drainPage(job) {
    while (!job.cancelled) {
      const {rev, page, owner, size} = job;
      if (owner?.kind !== 'pdf' && size && this.pages[page.idx] === page) {
        try {
          page.thumb = this.cb.onThumbPage?.(page, size) || pageThumbSvg(page, size);
        } catch (err) { this.cb.onSaveIssue?.('thumb', err, 0); }
      }
      try {
        await this.cb.onSavePage(page, owner);
      } catch (err) {
        if (job.cancelled) return true;
        job.failures++;
        this._scheduleWrite(job, Math.min(30000, 1000 * 2 ** Math.min(5, job.failures-1)));
        this.cb.onSaveIssue?.('write', err, job.failures);
        return false;
      }
      if (job.cancelled) return true;
      (this._lastWrite || (this._lastWrite = new WeakMap())).set(page, Date.now());
      if (job.rev !== rev) continue;
      this._pageWrites.delete(page.id);
      return true;
    }
    return true;
  }
  async _flushSave(docId) {
    const jobs = Array.from(this._pageWrites?.values() || []).filter(j => !docId || j.page.docId === docId);
    return (await Promise.all(jobs.map(j => this._writePage(j)))).every(Boolean);
  }
  async _retirePages(pages) {
    const removed = this._removedPages || (this._removedPages = new WeakSet());
    const flights = [];
    for (const page of pages) {
      removed.add(page);
      const job = this._pageWrites?.get(page.id);
      if (!job) continue;
      this._stopWriteTimer(job);
      job.cancelled = true;
      this._pageWrites.delete(page.id);
      if (job.flight) flights.push(job.flight);
    }
    await Promise.all(flights);
  }
  /* 历史快照 = 笔迹 + 块 的组合（旧格式纯笔迹数组也能读）；剥离运行期缓存 _bb/_svg，保留已烘焙 gx 避免重算 */
  _snap(i) {
    const p = this.pages[i], images = [];
    // Image strings are immutable. Share them directly instead of re-encoding on each edit.
    const pack = (items, key) => items?.map((item,idx) => {
      if (typeof item?.src !== 'string' || !item.src.startsWith('data:image/')) return item;
      images.push({key,idx,src:item.src});
      return { ...item, src:null };
    });
    const json = JSON.stringify({ s:(p.strokes || []).map(st => this._cleanStroke(st)),
      b:pack(p.blocks || [],'b'), l:pack(p.layers,'l') || null, al:p.activeLayerId || null });
    return images.length ? {json, images, length:json.length + images.reduce((n,v)=>n+v.src.length,0)} : json;
  }
  _applySnap(i, snapStr) {
    let o;
    try {
      o = JSON.parse(snapStr.json || snapStr);
      if (snapStr.images) for (const {key,idx,src} of snapStr.images) o[key][idx].src = src;
    } catch (e) { return; }
    if (Array.isArray(o)) { this.pages[i].strokes = o; }
    else {
      this.pages[i].strokes = o.s || [];
      this.pages[i].blocks = o.b || [];
      if (o.l) this.pages[i].layers = o.l;
      if (o.al) this.pages[i].activeLayerId = o.al;
    }
    if (this.blockSel && this.blockSel.page === i) this.blockSel = null;
    this.refreshPaper(i);
  }
  undo() { this._stepHistory(false); }
  redo() { this._stepHistory(true); }
  _stepHistory(redo) {
    const from = redo ? this.redoStack : this.history, to = redo ? this.history : this.redoStack;
    const h = from[from.length-1]; if (!h) return;
    const source = redo ? '_redoBytes' : '_histBytes', dest = redo ? '_histBytes' : '_redoBytes';
    this.selection = null;
    if (!this._restoreHistory(h,redo)) {
      if (typeof pushErr === 'function') pushErr('history-conflict', 'Page or stroke order changed');
      return;
    }
    const size = this._entryBytes(h);
    from.pop(); this[source] = Math.max(0, (this[source] || 0) - size);
    if (redo) h.ts = Date.now(); else h.redoTs = Date.now();
    to.push(h); this[dest] = (this[dest] || 0) + size;
    this._trimHistory(to,dest);
    this._emitHistory(); this._save(h.page);
    if (this.cb.onSelection) this.cb.onSelection(false);
    if (this.cb.onBlockSel) this.cb.onBlockSel(false);
  }

  /* ----- 输入 ----- */
  _bind() {
    const w = this.wrap;
    w.addEventListener('pointerdown', e => this._down(e));
    w.addEventListener('pointermove', e => this._move(e));
    w.addEventListener('pointerup', e => this._up(e, false));
    w.addEventListener('pointercancel', e => this._up(e, true));
    w.addEventListener('lostpointercapture', e => this._up(e, false));
    w.addEventListener('wheel', e => {
      if (e.ctrlKey) { // 桌面调试缩放
        e.preventDefault();
        const p = this._wrapPos(e);
        const f = e.deltaY < 0 ? 1.08 : 0.92;
        this._zoomAt(p.x, p.y, this.scale * f);
      } else {
        this.ty -= e.deltaY; this.tx -= e.deltaX;
        this._clampPan(); this.applyTransform();
      }
    }, { passive: false });
    w.addEventListener('contextmenu', e => e.preventDefault());
  }
  _penTouch() { this.lastPenActivity = Date.now(); }
  _penGuardActive() { return Date.now() - this.lastPenActivity < PEN_GUARD_MS; }
  /* 掌触守卫诊断（v0.82）：记录候选触点的关键判决，供诊断报告 Palm log 行读 */
  _palmLog(ev, rec, extra) {
    try { const L = (window.__palmLog = window.__palmLog || []); L.push({ t: Math.round(performance.now() / 100) / 10, ev, w: rec ? Math.round(rec.w || 0) : -1, h: rec ? Math.round(rec.h || 0) : -1, x: extra || '' }); if (L.length > 14) L.shift(); } catch (err) {}
  }
  _inWriteSession() { return (performance.now() - this.lastStrokeEnd < 1500) || this._penGuardActive(); }

  /* ---------- 图形工具（v0.33 内置：图章笔 + 引线笔） ----------
     不走自由笔迹管线：按页面坐标直接构造 pen 笔迹（烘焙 gx），
     一次 _snap/_commit 落库——撤销一步、橡皮/套索与普通笔迹同等待遇。 */
  setStamp(shape, size) { if (shape && shape !== this.stampShape) { if (this._lineReset) this._lineReset(); this.stampShape = shape; } if (size) this.stampSize = size; }
  _addStrokes(page, strokes) {
    if (!strokes.length) return;
    const before = this._snap(page);
    for (const st of strokes) { bakeGx(st); this.pages[page].strokes.push(st); }
    this._commit(page, before, this._snap(page));
    this.renderPage(page);
  }
  _stampStrokes(cx, cy) {
    const R = this.stampSize || 26, w = Math.max(1.8, (this.size || 3) * 0.6), col = this.color;
    const P = (x, y) => [cx + x, cy + y, 0.5];
    const mk = pts => ({ tool: 'pen', color: col, width: w, pts });
    const shape = this.stampShape || 'star';
    if (shape === 'circle') {
      const pts = [];
      for (let i = 0; i <= 26; i++) { const a = i / 26 * Math.PI * 2; pts.push(P(Math.cos(a) * R, Math.sin(a) * R)); }
      return [mk(pts)];
    }
    if (shape === 'check') return [mk([P(-0.75 * R, 0.02 * R), P(-0.28 * R, 0.48 * R), P(0.8 * R, -0.5 * R)])];
    if (shape === 'question') {
      const pts = [], ccy = -0.3 * R, rr = 0.4 * R;
      for (let i = 0; i <= 12; i++) { const a = Math.PI * 0.85 - (i / 12) * Math.PI * 1.55; pts.push(P(Math.cos(a) * rr, ccy - Math.sin(a) * rr)); }
      pts.push(P(0.02 * R, 0.28 * R));
      return [mk(pts), { tool: 'pen', color: col, width: w * 2.1, pts: [P(0, 0.68 * R)] }];
    }
    const pts = [];
    for (let i = 0; i <= 10; i++) { const a = -Math.PI / 2 + i * Math.PI / 5, r = i % 2 ? R * 0.45 : R; pts.push(P(Math.cos(a) * r, Math.sin(a) * r)); }
    return [mk(pts)];
  }
  _leaderStrokes(d) {
    const w = Math.max(1.8, (this.size || 3) * 0.7), col = this.penColor || this.color;
    const out = [{ tool: 'pen', color: col, width: 9, pts: [[d.x0, d.y0, 0.5]] }];
    const raw = (d.pts && d.pts.length >= 2) ? d.pts : [[d.x0, d.y0], [d.x1, d.y1]];
    let len = 0;
    for (let i = 1; i < raw.length; i++) len += Math.hypot(raw[i][0] - raw[i - 1][0], raw[i][1] - raw[i - 1][1]);
    if (len < 8) return out;
    // ---- 规整拟合（v0.33.3）：稳→直，有曲率→二次贝塞尔，S 形→回退采样 ----
    const P0 = raw[0], P2 = raw[raw.length - 1];
    const chord = Math.hypot(P2[0] - P0[0], P2[1] - P0[1]);
    let path = raw, tan = null;
    if (chord > 1) {
      const ux = (P2[0] - P0[0]) / chord, uy = (P2[1] - P0[1]) / chord;
      let maxD = 0, minD = 0, mPt = null, absD = 0;
      for (const p of raw) {
        const dv = -(p[0] - P0[0]) * uy + (p[1] - P0[1]) * ux; // 带符号垂直偏差
        if (dv > maxD) maxD = dv;
        if (dv < minD) minD = dv;
        if (Math.abs(dv) > absD) { absD = Math.abs(dv); mPt = p; }
      }
      const dev = absD;
      const tol = Math.max(2.5, chord * 0.025);
      const sCurve = maxD > tol && minD < -tol && Math.min(maxD, -minD) > 0.3 * dev;
      if (dev <= tol) { path = [P0, P2]; tan = [ux, uy]; }
      else if (!sCurve && mPt) {
        // 控制点反推：让贝塞尔中点穿过用户偏离最大的点
        const c = [2 * mPt[0] - 0.5 * (P0[0] + P2[0]), 2 * mPt[1] - 0.5 * (P0[1] + P2[1])];
        const n = Math.min(40, Math.max(8, Math.round(chord / 5)));
        path = [];
        for (let i2 = 0; i2 <= n; i2++) {
          const t = i2 / n, a = (1 - t) * (1 - t), b = 2 * (1 - t) * t, e = t * t;
          path.push([a * P0[0] + b * c[0] + e * P2[0], a * P0[1] + b * c[1] + e * P2[1]]);
        }
        const tl = Math.hypot(P2[0] - c[0], P2[1] - c[1]) || 1;
        tan = [(P2[0] - c[0]) / tl, (P2[1] - c[1]) / tl];
      }
    }
    out.push({ tool: 'pen', color: col, width: w, pts: path.map(p => [p[0], p[1], 0.5]) });
    // ---- 箭头：方向优先用拟合末端切线，否则末段方向 ----
    const tip = path[path.length - 1];
    let ux2, uy2;
    if (tan) { ux2 = tan[0]; uy2 = tan[1]; }
    else {
      let px = path[0][0], py = path[0][1];
      for (let i = path.length - 2; i >= 0; i--) { if (Math.hypot(tip[0] - path[i][0], tip[1] - path[i][1]) >= 6) { px = path[i][0]; py = path[i][1]; break; } }
      const dl = Math.hypot(tip[0] - px, tip[1] - py) || 1; ux2 = (tip[0] - px) / dl; uy2 = (tip[1] - py) / dl;
    }
    const L = 10;
    const rot = (vx, vy, t) => [vx * Math.cos(t) - vy * Math.sin(t), vx * Math.sin(t) + vy * Math.cos(t)];
    const v1 = rot(ux2, uy2, Math.PI - 0.44), v2 = rot(ux2, uy2, Math.PI + 0.44);
    out.push({ tool: 'pen', color: col, width: w, pts: [[tip[0] + v1[0] * L, tip[1] + v1[1] * L, 0.5], [tip[0], tip[1], 0.5], [tip[0] + v2[0] * L, tip[1] + v2[1] * L, 0.5]] });
    return out;
  }

  /* （v0.92.0 起 Tab 章改为实心标签块，_tabStrokes 轮廓画法已移除） */
  _shapeDown(pos, pointerId) {
    if (this.tool === 'stamp' && this.stampShape === 'line') {
      if (this.lineWork) this.lineConfirm();
      /* 直线章（v1.1.0）：行为判定——拖出一条线，或轻点落起点、再轻点落终点（无任何文字提示） */
      if (this.linePend) { const p0 = this.linePend; this._linePendClear(); this._lineDetermine(p0.page, p0.x, p0.y, pos); return; }
      this.shapeDrag = { kind: 'line', id: pointerId, page: pos.page, x0: pos.x, y0: pos.y, x1: pos.x, y1: pos.y, pts: [[pos.x, pos.y]] };
      const svgL = this.svgEls[pos.page];
      if (svgL) {
        const ns = 'http://www.w3.org/2000/svg';
        const g = document.createElementNS(ns, 'g'); g.setAttribute('class', 'shape-preview');
        const ln = document.createElementNS(ns, 'line');
        ln.setAttribute('x1', pos.x); ln.setAttribute('y1', pos.y); ln.setAttribute('x2', pos.x); ln.setAttribute('y2', pos.y);
        ln.setAttribute('stroke', this.color); ln.setAttribute('stroke-width', Math.max(1.8, (this.size || 3) * 0.6)); ln.setAttribute('stroke-linecap', 'round');
        g.appendChild(ln); svgL.appendChild(g);
        this.shapeDrag.el = g; this.shapeDrag.lineEl = ln;
      }
      return;
    }
    if (this.linePend) this._linePendClear();
    if (this.tool === 'stamp' && this.stampShape === 'tab') {
      /* Tab 章（v0.92.0）：引擎只报落点——宿主在落点建实心标签块并同步侧边签，不再落笔迹轮廓 */
      if (this.cb && this.cb.onTabStamp) this.cb.onTabStamp({ page: pos.page, x: pos.x, y: pos.y });
      return;
    }
    if (this.tool === 'stamp' && this.stampShape === 'star') {
      /* Star 章（v1.0.0）：落点建星星块（标准五角星矢量、圆角粗边；点按切换填充），不再落笔迹 */
      if (this.cb && this.cb.onStarStamp) this.cb.onStarStamp({ page: pos.page, x: pos.x, y: pos.y });
      return;
    }
    if (this.tool === 'stamp' && this.stampShape === 'check') {
      /* Check 章（v0.94.0）：落点建复选框块（灰框灰勾，点按切换为绿勾），不再落笔迹 */
      if (this.cb && this.cb.onCheckStamp) this.cb.onCheckStamp({ page: pos.page, x: pos.x, y: pos.y });
      return;
    }
    if (this.tool === 'stamp' && this.stampShape !== 'leader') { this._addStrokes(pos.page, this._stampStrokes(pos.x, pos.y)); return; }
    if (this.tool === 'leader' || (this.tool === 'stamp' && this.stampShape === 'leader')) {
      this.shapeDrag = { id: pointerId, page: pos.page, x0: pos.x, y0: pos.y, x1: pos.x, y1: pos.y, pts: [[pos.x, pos.y]] };
      const svg = this.svgEls[pos.page];
      if (svg) {
        const ns = 'http://www.w3.org/2000/svg';
        const g = document.createElementNS(ns, 'g'); g.setAttribute('class', 'shape-preview');
        const ln = document.createElementNS(ns, 'polyline');
        ln.setAttribute('points', pos.x + ',' + pos.y);
        ln.setAttribute('fill', 'none');
        ln.setAttribute('stroke', this.penColor || this.color); ln.setAttribute('stroke-width', Math.max(1.8, (this.size || 3) * 0.7)); ln.setAttribute('stroke-linecap', 'round'); ln.setAttribute('stroke-linejoin', 'round');
        const cc = document.createElementNS(ns, 'circle');
        cc.setAttribute('cx', pos.x); cc.setAttribute('cy', pos.y); cc.setAttribute('r', 4.5); cc.setAttribute('fill', this.penColor || this.color);
        g.appendChild(ln); g.appendChild(cc); svg.appendChild(g);
        this.shapeDrag.el = g; this.shapeDrag.line = ln;
      }
    }
  }
  _shapeMove(e) {
    const d = this.shapeDrag; if (!d) return;
    const pos = this._pagePos(e); if (!pos || pos.page !== d.page) return;
    d.x1 = pos.x; d.y1 = pos.y;
    const lp = d.pts[d.pts.length - 1];
    if (!lp || Math.hypot(pos.x - lp[0], pos.y - lp[1]) >= 2.5) d.pts.push([pos.x, pos.y]);
    if (d.kind === 'line') { if (d.lineEl) { d.lineEl.setAttribute('x2', pos.x); d.lineEl.setAttribute('y2', pos.y); } return; }
    if (d.line) d.line.setAttribute('points', d.pts.map(p => p[0] + ',' + p[1]).join(' '));
  }
  _shapeUp(cancelled) {
    const d = this.shapeDrag; if (!d) return; this.shapeDrag = null;
    if (d.el) d.el.remove();
    if (d.kind === 'line') {
      if (!cancelled) {
        let path = 0; for (let i = 1; i < d.pts.length; i++) path += Math.hypot(d.pts[i][0] - d.pts[i - 1][0], d.pts[i][1] - d.pts[i - 1][1]);
        const disp = Math.hypot(d.x1 - d.x0, d.y1 - d.y0);
        if (disp > 7 || path > 12) this._lineDetermine(d.page, d.x0, d.y0, { x: d.x1, y: d.y1 });
        else this._linePendSet(d.page, d.x0, d.y0);
      }
      return;
    }
    if (!cancelled) {
      const lp = d.pts[d.pts.length - 1];
      if (!lp || Math.hypot(d.x1 - lp[0], d.y1 - lp[1]) > 0.5) d.pts.push([d.x1, d.y1]);
      this._addStrokes(d.page, this._leaderStrokes(d));
    }
  }
  /* 直线章状态机（v1.1.0）：linePend=已落起点待终点；lineWork=已确定待选样式，
     预览只是 SVG，lineConfirm 才把样式烘焙成笔迹落库，lineDiscard 零痕迹 */
  _linePendSet(page, x, y) {
    this._linePendClear();
    this.linePend = { page, x, y };
    const svg = this.svgEls[page]; if (!svg) return;
    const ns = 'http://www.w3.org/2000/svg';
    const g = document.createElementNS(ns, 'g'); g.setAttribute('class', 'line-pend');
    const ring = document.createElementNS(ns, 'circle');
    ring.setAttribute('cx', x); ring.setAttribute('cy', y); ring.setAttribute('r', 8); ring.setAttribute('fill', 'none'); ring.setAttribute('stroke', this.color); ring.setAttribute('stroke-width', 1.6); ring.setAttribute('opacity', '.55');
    const dot = document.createElementNS(ns, 'circle');
    dot.setAttribute('cx', x); dot.setAttribute('cy', y); dot.setAttribute('r', 4); dot.setAttribute('fill', this.color); dot.setAttribute('stroke', '#fff'); dot.setAttribute('stroke-width', 1.4);
    g.appendChild(ring); g.appendChild(dot); svg.appendChild(g);
    this.linePendEl = g;
  }
  _linePendClear() { if (this.linePendEl) this.linePendEl.remove(); this.linePendEl = null; this.linePend = null; }
  _lineDetermine(page, x0, y0, p1) {
    if (Math.hypot(p1.x - x0, p1.y - y0) < 8) return;
    this.lineWork = { page, x0, y0, x1: p1.x, y1: p1.y, len: Math.hypot(p1.x - x0, p1.y - y0), flags: { double: false, dash: false, wavy: false }, el: null, vtx: this.tx, vty: this.ty, vs: this.scale };
    this._lineDrawPreview();
    if (this.cb && this.cb.onLineReady) this.cb.onLineReady({ page, x: p1.x, y: p1.y });
  }
  _lineGeom() { const lw = this.lineWork; const dx = lw.x1 - lw.x0, dy = lw.y1 - lw.y0, len = Math.hypot(dx, dy) || 1; return { len, ux: dx / len, uy: dy / len, nx: -dy / len, ny: dx / len, w: Math.max(1.8, (this.size || 3) * 0.6) }; }
  _linePaths() {
    /* 样式可叠加（v1.1.1）：波浪改基线形、双线复制偏移、虚线最后切分——三者任意组合 */
    const lw = this.lineWork, gm = this._lineGeom();
    let base;
    if (lw.flags.wavy) { const amp = Math.max(2.2, gm.w * 1.05), wl = 20, steps = Math.max(2, Math.ceil(gm.len / 2.5)); base = []; for (let i = 0; i <= steps; i++) { const t = gm.len * i / steps, s = Math.sin(2 * Math.PI * t / wl) * amp; base.push([lw.x0 + gm.ux * t + gm.nx * s, lw.y0 + gm.uy * t + gm.ny * s]); } }
    else base = [[lw.x0, lw.y0], [lw.x1, lw.y1]];
    if (!lw.flags.double) return [base];
    const o = Math.max(3, gm.w * 1.6) / 2;
    return [base.map(p => [p[0] + gm.nx * o, p[1] + gm.ny * o]), base.map(p => [p[0] - gm.nx * o, p[1] - gm.ny * o])];
  }
  _lineDrawPreview() {
    const lw = this.lineWork; if (!lw) return;
    const svg = this.svgEls[lw.page]; if (!svg) return;
    if (lw.el) lw.el.remove();
    const ns = 'http://www.w3.org/2000/svg', gm = this._lineGeom(), col = this.color;
    const g = document.createElementNS(ns, 'g'); g.setAttribute('class', 'line-preview');
    const wMul = lw.flags.double ? 0.85 : 1;
    for (const pts of this._linePaths()) {
      const p = document.createElementNS(ns, 'path');
      p.setAttribute('d', pts.map((q, i) => (i ? 'L' : 'M') + q[0].toFixed(1) + ' ' + q[1].toFixed(1)).join(' '));
      p.setAttribute('fill', 'none'); p.setAttribute('stroke', col); p.setAttribute('stroke-width', (gm.w * wMul).toFixed(1));
      p.setAttribute('stroke-linecap', 'round'); p.setAttribute('stroke-linejoin', 'round');
      if (lw.flags.dash) p.setAttribute('stroke-dasharray', Math.max(9, gm.w * 3.4).toFixed(1) + ' ' + Math.max(6.5, gm.w * 2.4).toFixed(1));
      g.appendChild(p);
    }
    svg.appendChild(g); lw.el = g;
  }
  _dashSegments(pts, dash, gap) {
    const segs = [];
    let cur = [pts[0].slice()], drawing = true, remain = dash;
    for (let i = 1; i < pts.length; i++) {
      const a = pts[i - 1], b = pts[i], segLen = Math.hypot(b[0] - a[0], b[1] - a[1]);
      let t = 0;
      while (t < segLen - 0.001) {
        const step = Math.min(remain, segLen - t), f = (t + step) / segLen;
        const px = a[0] + (b[0] - a[0]) * f, py = a[1] + (b[1] - a[1]) * f;
        if (drawing) cur.push([px, py]);
        t += step; remain -= step;
        if (remain <= 0.001) {
          if (drawing) { segs.push(cur); cur = null; } else cur = [[px, py]];
          drawing = !drawing; remain = drawing ? dash : gap;
        }
      }
    }
    if (drawing && cur && cur.length > 1) segs.push(cur);
    return segs.filter(s => { let L = 0; for (let i = 1; i < s.length; i++) L += Math.hypot(s[i][0] - s[i - 1][0], s[i][1] - s[i - 1][1]); return L > 0.4; });
  }
  _lineStrokes() {
    const lw = this.lineWork, gm = this._lineGeom(), col = this.color, w = gm.w;
    const P = p => [p[0], p[1], 0.5], mk = (pts, ww) => ({ tool: 'pen', color: col, width: ww || w, pts });
    const wMul = lw.flags.double ? 0.85 : 1, out = [];
    for (const path of this._linePaths()) {
      if (lw.flags.dash) { for (const seg of this._dashSegments(path, Math.max(9, w * 3.4), Math.max(6.5, w * 2.4))) out.push(mk(seg.map(P), w * wMul)); }
      else out.push(mk(path.map(P), w * wMul));
    }
    return out;
  }
  lineToggleStyle(f) { if (!this.lineWork) return; this.lineWork.flags[f] = !this.lineWork.flags[f]; this._lineDrawPreview(); }
  /* 绕起点转角（v1.1.2）：a 为页面坐标方向角（舞台无旋转变换，与屏幕方向角一致），长度不变 */
  lineRotate(a) { const lw = this.lineWork; if (!lw) return; lw.x1 = lw.x0 + lw.len * Math.cos(a); lw.y1 = lw.y0 + lw.len * Math.sin(a); this._lineDrawPreview(); }
  lineConfirm() { const lw = this.lineWork; if (!lw) return; const strokes = this._lineStrokes(); this._lineCleanup(); this._addStrokes(lw.page, strokes); if (this.cb && this.cb.onLineDone) this.cb.onLineDone(); }
  lineDiscard() { if (!this.lineWork) return; this._lineCleanup(); if (this.cb && this.cb.onLineDone) this.cb.onLineDone(); }
  _lineCleanup() { if (this.lineWork && this.lineWork.el) this.lineWork.el.remove(); this.lineWork = null; }
  _lineReset() { this._linePendClear(); this.lineDiscard(); }
  _down(e) {
    if (this.capture) return;
    if (this.captureArm && !this.capture) {
      const pos = this._pagePos(e);
      if (pos) {
        this.capture = { id: e.pointerId, page: pos.page, pts: [[pos.x, pos.y]] };
        this._drawCapture();
        return;
      }
    }
    if (this._fling) this._cancelFling();
    if (this.reboundAnim) { cancelAnimationFrame(this.reboundAnim); this.reboundAnim = null; }
    // 只排除角标/设置弹窗等 UI 件；灰色空白区也是画布，必须能接手势（否则页面
    // 被拖偏后点在灰区上不启动平移/捏合，会“卡死”在灰区）
    if (e.target.closest && e.target.closest('#zoom-badge, #page-badge, #pageset-pop')) return;
    this.wrap.setPointerCapture && e.pointerId != null && this.wrap.setPointerCapture(e.pointerId);
    if (e.pointerType === 'pen') {
      this._penTouch();
      this.swallowed.delete(e.pointerId); // 手势所有者永不被吞
      if (this.ink) return;
      // 笔可抢占非捏合的陈旧触摸手势（先结算）
      if (this.pan && !this.pinch) { this._rollbackPan(); this.pan = null; }
      if (this.panCand && !this.pinch) { const cr = this.touches.get(this.panCand.id); this._palmLog('discard-by-pen', cr); this.panCand = null; }
      if (this.pinch) return; // 捏合中笔不介入
      if (this.tool === 'hand') { // 手形：笔拖动平移
        const p = this._wrapPos(e);
        this.pan = { id: e.pointerId, sx: p.x, sy: p.y, stx: this.tx, sty: this.ty, byPen: true };
        return;
      }
      const pos = this._pagePos(e); if (!pos) { try { (window.__inkLog = window.__inkLog || []).push({ page: -1, y: -1, tool: this.tool }); } catch (err) {} return; }
      try { const L = (window.__inkLog = window.__inkLog || []); const tg = e.target; L.push({ page: pos.page, y: Math.round(pos.y), tool: this.tool, pf: this.tool === 'pen' ? this._penFeel() : null, pd: this.tool === 'pen' ? (this.penDensity == null ? 1 : this.penDensity) : null, el: tg ? tg.tagName + (tg.className && typeof tg.className === 'string' && tg.className ? '.' + tg.className.split(' ')[0] : '') : '?' }); if (L.length > 10) L.shift(); } catch (err) {}
      if (this._blockPress(e, pos)) return;
      if (this.tool === 'lasso') { this._lassoDown(pos, e.pointerId); return; }
      if (this.tool === 'stamp' || this.tool === 'leader') { this._shapeDown(pos, e.pointerId); return; }
      const before = this._inputBefore(pos.page);
      if (this.tool === 'pen' || this.tool === 'highlighter') this._sweepTemps();
      if ((this.tool === 'highlighter' && (this.hlMode === 'row' || this.hlMode === 'cell')) || (this.tool === 'pen' && (this.penMode === 'row' || this.penMode === 'cell'))) {
        const isPen = this.tool === 'pen';
        this.ink = { id: e.pointerId, page: pos.page, tool: 'hlFill', fillMode: isPen ? this.penMode : this.hlMode,
                     cellShape: isPen ? (this.penCellShape || 'square') : (this.hlCellShape || 'square'),
                     solid: isPen, capSeg: null, before,
                     filled: new Set(), befores: new Map([[pos.page, before]]), dirtyPages: new Set(), changed: false, t0: performance.now() };
        this._fillAt(this.ink, pos);
        return;
      }
      this.ink = { id: e.pointerId, page: pos.page, tool: this.tool, before,
                   pts: [[pos.x, pos.y, Math.max(e.pressure || 0, 0.05)]], eraseTrail: [[pos.x, pos.y]], changed: false, t0: performance.now() };
      if (this.tool === 'eraserPartial' || this.tool === 'eraserStroke') {
        this._eraseAt(pos, true);
        this._drawEraserCursor(this.ink, pos);
      }
      return;
    }
    if (e.pointerType === 'mouse') {
      if (e.button !== 0) return;
      if (this.tool === 'hand') {
        const p = this._wrapPos(e);
        this.pan = { id: e.pointerId, sx: p.x, sy: p.y, stx: this.tx, sty: this.ty, byPen: true };
        return;
      }
      const pos = this._pagePos(e); if (!pos) return;
      if (this._blockPress(e, pos)) return;
      if (this.tool === 'stamp' || this.tool === 'leader') { this._shapeDown(pos, e.pointerId); return; }
      const before = this._inputBefore(pos.page);
      if (this.tool === 'pen' || this.tool === 'highlighter') this._sweepTemps();
      if ((this.tool === 'highlighter' && (this.hlMode === 'row' || this.hlMode === 'cell')) || (this.tool === 'pen' && (this.penMode === 'row' || this.penMode === 'cell'))) {
        const isPen = this.tool === 'pen';
        this.ink = { id: e.pointerId, page: pos.page, tool: 'hlFill', fillMode: isPen ? this.penMode : this.hlMode,
                     cellShape: isPen ? (this.penCellShape || 'square') : (this.hlCellShape || 'square'),
                     solid: isPen, capSeg: null, before,
                     filled: new Set(), befores: new Map([[pos.page, before]]), dirtyPages: new Set(), changed: false, mouse: true, t0: performance.now() };
        this._fillAt(this.ink, pos);
        return;
      }
      this.ink = { id: e.pointerId, page: pos.page, tool: this.tool, before,
                   pts: [[pos.x, pos.y, 0.5]], eraseTrail: [[pos.x, pos.y]], changed: false, mouse: true, t0: performance.now() };
      if (this.tool === 'lasso') { // 鼠标也允许套索（桌面调试）：命中手柄/选区内部优先
        this.ink = null;
        this._lassoDown(pos, e.pointerId);
      }
      if (this.tool === 'eraserPartial' || this.tool === 'eraserStroke') {
        this._eraseAt(pos, true);
        this._drawEraserCursor(this.ink, pos);
      }
      return;
    }
    // ---- touch ----
    const rec = { id: e.pointerId, x: e.clientX, y: e.clientY, w: e.width || 0, h: e.height || 0,
                  sw: e.width || 0, sh: e.height || 0 };
    this.touches.set(e.pointerId, rec);
    // 落下即大接触面 → 掌，直接吞
    if (rec.w >= 44 || rec.h >= 44) { this._palmLog('swallow44', rec); this.swallowed.add(e.pointerId); return; }
    if (this.ink) {
      // 电容笔模式：书写（笔/荧光）中第二指落下（掌面已在上方吞掉）→ 取消当前笔迹，转双指捏合，方便不换工具挪页
      if (this.capMode && this.ink.capTouch && (this.ink.tool === 'pen' || this.ink.tool === 'highlighter')) {
        const ink0 = this.ink; this.ink = null;
        const svg0 = this.svgEls[ink0.page];
        if (svg0) { const t0 = svg0.querySelector('.temp-stroke'); if (t0) t0.remove(); }
        this._liveClear();
        const first = this.touches.get(ink0.id);
        if (first) { this._startPinch(first, rec); return; }
      }
      this.swallowed.add(e.pointerId); return;
    } // 笔在写，新触点不参与
    // 笔在场守卫：单独 touch 吞掉；已有被守卫的触点时第二个触点提升为捏合
    if (this._penGuardActive() && !this.pinch) {
      if (this.guarded.size === 0 && !this.pan) { this.guarded.add(e.pointerId); return; }
      if (this.guarded.size === 1) {
        const firstId = [...this.guarded][0];
        this.guarded.clear();
        const r1 = this.touches.get(firstId);
        if (r1) this._startPinch(r1, rec);
        return;
      }
    }
    if (this.pinch) { this.swallowed.add(e.pointerId); return; } // 第三指吞掉
    if (this.pan || this.panCand) { // 第二指 → 提升捏合（候选同样算第一指）
      const o = this.pan || this.panCand;
      const first = this.touches.get(o.id) || { x: o.sx, y: o.sy, id: o.id };
      this.pan = null; this.panCand = null;
      this._startPinch(first, rec);
      return;
    }
    if (this.blockDrag) {
      // 已有块拖拽时第二指落下：提升为捏合（图内→坐标系捏合，否则→页面捏合，_startPinch 内判定）
      const first = this.touches.get(this.blockDrag.id);
      if (first) { this._startPinch(first, rec); return; }
      this.swallowed.add(e.pointerId); return;
    }
    const tpos = this._pagePos(e);
    if (tpos && this._blockPress(e, tpos)) return;
    // 电容笔模式：单 touch 触点（非手形工具）按笔处理——落墨/橡皮/套索，压感固定 0.5
    if (this.capMode && this.tool !== 'hand' && tpos) {
      if (this.tool === 'lasso') { this._lassoDown(tpos, e.pointerId); return; }
      if (this.tool === 'stamp' || this.tool === 'leader') { this._shapeDown(tpos, e.pointerId); return; }
      const before = this._inputBefore(tpos.page);
      if (this.tool === 'pen' || this.tool === 'highlighter') this._sweepTemps();
      this.ink = { id: e.pointerId, page: tpos.page, tool: this.tool, before, capTouch: true,
                   pts: [[tpos.x, tpos.y, 0.5]], eraseTrail: [[tpos.x, tpos.y]], changed: false, t0: performance.now() };
      if (this.tool === 'eraserPartial' || this.tool === 'eraserStroke') {
        this._eraseAt(tpos, true);
        this._drawEraserCursor(this.ink, tpos);
      }
      return;
    }
    const p = this._wrapPos(e);
    // 待定平移（v0.82）：单指先候选——未证伪为掌面前不应用任何位移，
    // 掌落下/挪动不再先滑后回滚；确认后以落点为原点接管，总位移精确。
    this.panCand = { id: e.pointerId, sx: p.x, sy: p.y, stx: this.tx, sty: this.ty, t0: performance.now() };
    this._palmLog('cand', rec, this._inWriteSession() ? 'sess' : '');
  }

  _startPinch(r1, r2) {
    if (this.blockDrag) {
      const d = this.blockDrag; this.blockDrag = null;
      if (d.befores && d.moved) { for (const p of Object.keys(d.befores)) this._commit(+p, d.befores[p], this._snap(+p)); }
      else this.renderBlocks(d.page);
    }
    if (this.blockSel) {
      const blk = (this.pages[this.blockSel.page].blocks || []).find(b => b.id === this.blockSel.id);
      if (blk && blk.type === 'graph') {
        const pa = this._pagePos({ clientX: r1.x, clientY: r1.y });
        const pb = this._pagePos({ clientX: r2.x, clientY: r2.y });
        const inBlk = p => p && p.page === this.blockSel.page
          && p.x >= blk.x && p.x <= blk.x + blk.w && p.y >= blk.y && p.y <= blk.y + blk.h;
        if (inBlk(pa) && inBlk(pb)) {
          this.graphPinch = { idA: r1.id, idB: r2.id, page: this.blockSel.page, blkId: blk.id,
            d0: Math.max(dist(r1.x, r1.y, r2.x, r2.y), 1), view0: blk.view || 10, moved: false };
          return;
        }
      }
    }
    this.stage.style.willChange = 'transform'; // 手势期间保层；落定后撤掉以按新倍率重栅格（保矢量清晰）
    const a = this._wrapPos({ clientX: r1.x, clientY: r1.y });
    const b = this._wrapPos({ clientX: r2.x, clientY: r2.y });
    this.pinch = { idA: r1.id, idB: r2.id,
      s0: this.scale, tx0: this.tx, ty0: this.ty, // 供掌触降级时回滚
      dPrev: Math.max(dist(a.x, a.y, b.x, b.y), 1),
      mxPrev: (a.x + b.x) / 2, myPrev: (a.y + b.y) / 2 };
  }
  /* 平移跟随（自由平移 + 防抖，v0.22.1）：双轴都跟手；方向接近纯竖/纯横时把
     次轴位移按比例阻尼——纯轴向只放行 25%，越斜放行越多，≥约 27° 完全自由。
     竖滑时手指自然的横向漂移顶不到边界、不触发回弹；斜着拖又不受限。
     旧版起步 12px 后整段手势锁死单轴，Wind 2026-11-02 要求改掉。
     阻尼系数由「从手势起点算的总位移」逐帧现算，无状态、无跳变。 */
  _panFollow(e) {
    const pan = this.pan; if (!pan) return;
    const p = this._wrapPos(e);
    let dx = p.x - pan.sx, dy = p.y - pan.sy;
    if (this.viewLock) dx = 0; // 视图锁：只许竖直方向滑动
    const axm = Math.abs(dx), aym = Math.abs(dy);
    const mx = Math.max(axm, aym), mn = Math.min(axm, aym);
    if (mx > 0) {
      const f = 0.25 + 0.75 * clamp((mn / mx - 0.15) / 0.35, 0, 1);
      if (axm <= aym) dx *= f; else dy *= f;
    }
    this.tx = pan.stx + dx;
    this.ty = pan.sty + dy;
    this.applyTransform();
    // 速度采样（最近约 110ms 的位移），抬手时用来算惯性初速
    const now = performance.now();
    (pan.samples || (pan.samples = [])).push({ t: now, tx: this.tx, ty: this.ty });
    while (pan.samples.length > 2 && now - pan.samples[0].t > 110) pan.samples.shift();
  }
  /* 惯性滑行：快速甩动后按初速继续滑，指数衰减收尾；到边界硬停，新落指立即打断 */
  _startFling(pan) {
    const s = pan.samples || [];
    if (s.length < 2) return;
    const first = s[0], last = s[s.length - 1];
    const dt = Math.max(last.t - first.t, 1);
    let vx = (last.tx - first.tx) / dt, vy = (last.ty - first.ty) / dt;
    vx = clamp(vx * 1.3, -7, 7); vy = clamp(vy * 1.3, -7, 7);
    try { const PL = (window.__panLog = window.__panLog || []); PL.push([Math.round(vx * 100) / 100, Math.round(vy * 100) / 100]); if (PL.length > 5) PL.shift(); } catch (err) {}
    if (Math.hypot(vx, vy) < 0.3) return;
    this._fling = { vx, vy, last: performance.now() };
    if (this._flingRaf) cancelAnimationFrame(this._flingRaf);
    this._flingRaf = requestAnimationFrame(t => this._flingStep(t));
  }
  _flingStep(now) {
    const f = this._fling; if (!f) return;
    const dt = Math.min(Math.max(now - f.last, 1), 50);
    f.last = now;
    if (this.viewLock) f.vx = 0; // 视图锁：惯性不横滑
    this.tx += f.vx * dt; this.ty += f.vy * dt;
    const dec = Math.exp(-dt / 350);
    f.vx *= dec; f.vy *= dec;
    const bx = this.tx, by = this.ty;
    this._clampPan();
    if (this.tx !== bx) f.vx = 0;
    if (this.ty !== by) f.vy = 0;
    this.applyTransform();
    if ((f.vx === 0 && f.vy === 0) || Math.hypot(f.vx, f.vy) < 0.03) { this._fling = null; return; }
    this._flingRaf = requestAnimationFrame(t => this._flingStep(t));
  }
  _cancelFling() {
    this._fling = null;
    if (this._flingRaf) { cancelAnimationFrame(this._flingRaf); this._flingRaf = null; }
  }
  _rollbackPan() { if (this.pan) { this.tx = this.pan.stx; this.ty = this.pan.sty; this.applyTransform(); } }
  _rollbackPinch() {
    if (!this.pinch) return;
    this._tweenTo(this.pinch.tx0, this.pinch.ty0, this.pinch.s0);
  }
  _tweenTo(tx, ty, s) {
    if (this.viewLock) s = this.scale; // 视图锁：回弹/双击动画不改比例
    cancelAnimationFrame(this.reboundAnim);
    const from = { tx: this.tx, ty: this.ty, s: this.scale }, t0 = performance.now();
    const step = now => {
      const k = clamp((now - t0) / 190, 0, 1), e = 1 - Math.pow(1 - k, 3);
      this.tx = from.tx + (tx - from.tx) * e; this.ty = from.ty + (ty - from.ty) * e;
      this.scale = from.s + (s - from.s) * e;
      this.applyTransform();
      if (k < 1) this.reboundAnim = requestAnimationFrame(step);
      else this.stage.style.willChange = 'auto';
    };
    this.reboundAnim = requestAnimationFrame(step);
  }
  _zoomAt(px, py, ns) {
    if (this.viewLock) return; // 视图锁：比例不可变
    ns = clamp(ns, this.minScale, MAX_SCALE); // 硬夹，无过冲回弹（v0.68.0）
    const k = ns / this.scale;
    this.tx = px - (px - this.tx) * k; this.ty = py - (py - this.ty) * k;
    this.scale = ns; this.applyTransform();
  }
  /* 平移合法范围：内容四边之外各留 1.25 个视口的灰区（Wind 2026-11-09 定：
     每侧宽度大于屏幕宽度）。舞台隐藏（量不到尺寸）时返回 null、调用方不夹。 */
  _panRange() {
    const r = this.wrap.getBoundingClientRect();
    if (r.width < 50 || r.height < 50) return null;
    const cw = this.contentW * this.scale, ch = this.contentH * this.scale;
    const mx = r.width * 1.25, my = r.height * 1.25;
    return { minTx: r.width - cw - mx, maxTx: mx, minTy: r.height - ch - my, maxTy: my, mx, my };
  }
  _clampPan() {
    const pr = this._panRange(); if (!pr) return;
    this.tx = clamp(this.tx, pr.minTx, pr.maxTx);
    this.ty = clamp(this.ty, pr.minTy, pr.maxTy);
  }

  _demoteCheck(rec) {
    // 全程复查：尺寸中途长成掌面 → 降级
    const grew = (rec.w > rec.sw + 6) || (rec.h > rec.sh + 6);
    if (!grew) return false;
    if (rec.w >= 34 || (rec.w >= 26 && rec.h >= 26)) return true;
    return false;
  }

  _move(e) {
    if (this.shapeDrag) { if (e.pointerId === this.shapeDrag.id) this._shapeMove(e); return; }
    if (this.capture && this.capture.id === e.pointerId) {
      const pos = this._pagePos(e);
      if (pos && pos.page === this.capture.page) {
        const lp = this.capture.pts[this.capture.pts.length - 1];
        if (!lp || dist(pos.x, pos.y, lp[0], lp[1]) >= 2) {
          this.capture.pts.push([pos.x, pos.y]);
          this._drawCapture();
        }
      }
      return;
    }
    if (this.blockDrag && this.blockDrag.id === e.pointerId) { this._blockDragMove(e); return; }
    if (e.pointerType === 'pen') {
      this._penTouch();
      const evs = e.getCoalescedEvents ? e.getCoalescedEvents() : [e];
      for (const ev of evs) this._inkMove(ev);
      if (this.pan && this.pan.byPen && this.pan.id === e.pointerId) this._panFollow(e);
      if (this.lasso && this.lasso.id === e.pointerId) this._lassoMove(e);
      return;
    }
    if (e.pointerType === 'mouse') {
      if (this.ink && this.ink.mouse) { this._inkMove(e); return; }
      if (this.lasso && this.lasso.id === e.pointerId) { this._lassoMove(e); return; }
      if (this.pan && this.pan.byPen && this.pan.id === e.pointerId) this._panFollow(e);
      return;
    }
    // ---- touch ----
    const rec = this.touches.get(e.pointerId);
    if (!rec) return;
    rec.x = e.clientX; rec.y = e.clientY;
    if (e.width) rec.w = e.width; if (e.height) rec.h = e.height;
    // 电容笔模式：正在落墨/套索的触点直接走笔路径（跳过掌面降级，笔尖接触面中途变化不杀笔迹）
    if (this.ink && this.ink.capTouch && this.ink.id === e.pointerId) { this._inkMove(e); return; }
    if (this.lasso && this.lasso.id === e.pointerId) { this._lassoMove(e); return; }
    if (this.swallowed.has(e.pointerId) || this.guarded.has(e.pointerId)) return;
    if (this.panCand && this.panCand.id === e.pointerId) {
      const cand = this.panCand;
      if (this._demoteCheck(rec)) { this._palmLog('demote', rec); this.swallowed.add(e.pointerId); this.panCand = null; return; }
      const p = this._wrapPos(e);
      const disp = dist(p.x, p.y, cand.sx, cand.sy);
      const age = performance.now() - cand.t0;
      // 书写时段（抬笔 1.5s 内或笔守卫热）多隔离 160ms：掌挪动多在这窗内 settle/长大被抓；
      // 真滚动持续移动，160ms 后照常接管。非书写时段过了 9px 触摸阈值即接管（跟手不变）。
      if (disp > 9 && (!this._inWriteSession() || age > 160)) {
        this.pan = { id: cand.id, sx: cand.sx, sy: cand.sy, stx: cand.stx, sty: cand.sty, t0: cand.t0 };
        this.panCand = null;
        this._palmLog('promote', rec, Math.round(disp) + 'px/' + Math.round(age) + 'ms');
        this._panFollow(e);
      }
      return;
    }
    if (this._demoteCheck(rec)) {
      // 降级为掌：吞掉；平移回滚、捏合取消回弹
      this.swallowed.add(e.pointerId);
      if (this.pan && this.pan.id === e.pointerId) { this._rollbackPan(); this.pan = null; }
      if (this.graphPinch && (this.graphPinch.idA === e.pointerId || this.graphPinch.idB === e.pointerId)) {
        if (this.graphPinch.moved) this._save(this.graphPinch.page);
        this.graphPinch = null;
      }
      if (this.pinch && (this.pinch.idA === e.pointerId || this.pinch.idB === e.pointerId)) {
        this._rollbackPinch(); this.pinch = null;
        this.touches.forEach((r, id) => { if (id !== e.pointerId) this.swallowed.add(id); });
      }
      return;
    }
    if (this.graphPinch && (this.graphPinch.idA === e.pointerId || this.graphPinch.idB === e.pointerId)) {
      const gp = this.graphPinch;
      const other = this.touches.get(gp.idA === e.pointerId ? gp.idB : gp.idA);
      if (other) {
        const d = Math.max(dist(rec.x, rec.y, other.x, other.y), 1);
        const blk = (this.pages[gp.page].blocks || []).find(b => b.id === gp.blkId);
        if (blk) {
          const nv = clamp(gp.view0 * gp.d0 / d, 1, 80);
          if (nv !== blk.view) { blk.view = nv; gp.moved = true; this.renderBlocks(gp.page); }
        }
      }
      return;
    }
    if (this.pinch && (this.pinch.idA === e.pointerId || this.pinch.idB === e.pointerId)) {
      const other = this.touches.get(this.pinch.idA === e.pointerId ? this.pinch.idB : this.pinch.idA);
      if (!other) return;
      const a = this._wrapPos({ clientX: rec.x, clientY: rec.y });
      const b = this._wrapPos({ clientX: other.x, clientY: other.y });
      const d = Math.max(dist(a.x, a.y, b.x, b.y), 1);
      const mx = (a.x + b.x) / 2, my = (a.y + b.y) / 2;
      if (this.viewLock) { this.pinch.dPrev = d; this.pinch.mxPrev = mx; this.pinch.myPrev = my; return; } // 视图锁：捏合冻结（只更新跟踪量防解锁跳变）
      // 增量锚点：上一帧中点处的内容点精确跟到当前中点，误差不累积、不漂移
      const ns = clamp(this.scale * (d / this.pinch.dPrev), this.minScale, MAX_SCALE); // 硬夹，无过冲（取消回弹，v0.68.0）
      const k = ns / this.scale;
      this.tx = mx - (this.pinch.mxPrev - this.tx) * k;
      this.ty = my - (this.pinch.myPrev - this.ty) * k;
      this.scale = ns;
      this.pinch.dPrev = d; this.pinch.mxPrev = mx; this.pinch.myPrev = my;
      this.applyTransform();
      return;
    }
    if (this.pan && this.pan.id === e.pointerId) this._panFollow(e);
  }

  _stageXY(e) { const p = this._wrapPos(e); return [(p.x - this.tx) / this.scale, (p.y - this.ty) / this.scale]; }
  _pageAtY(sy) {
    const n = this.pages.length;
    if (!n || sy <= this.pageTops[0]) return 0;
    for (let i = 0; i < n - 1; i++) {
      if (sy < (this.pageTops[i] + this.pageSizes[i].h + this.pageTops[i + 1]) / 2) return i;
    }
    return n - 1;
  }
  _toPage(page, sx, sy, pr) {
    const ps = this.pageSizes[page];
    return [clamp(sx - this._pageLeft(page), 0, ps.w), clamp(sy - this.pageTops[page], 0, ps.h), pr];
  }
  /* 跨页笔迹（v0.23.0）：手势点列以舞台坐标为母本（ink.spts）；ink.pts 仍是
     「活动页那一段」的页坐标，live 渲染与抬笔逻辑照旧。跨页瞬间在页界
     （相邻两页 gap 中点）插值切开：前段存 ink.doneSegs 并定稿显示，新页以
     交叉点为首点续写；落库时逐段存回各自的页（续段带 cont、不起笔收尖），
     橡皮、撤销、导出等仍按页工作，数据结构不变。 */
  _ensureStage(ink) {
    if (ink.spts) return;
    ink.startPage = ink.page;
    const p0 = ink.pts && ink.pts[0];
    ink.spts = p0 ? [[this._pageLeft(ink.page) + p0[0], this.pageTops[ink.page] + p0[1], p0[2] == null ? 0.5 : p0[2]]] : [];
    ink.doneSegs = [];
    if (ink.tool === 'eraserPartial' || ink.tool === 'eraserStroke') {
      const t0 = ink.eraseTrail && ink.eraseTrail[0];
      ink.eraseTrail = t0 ? [[this._pageLeft(ink.page) + t0[0], this.pageTops[ink.page] + t0[1]]] : [];
      ink._eraseIdx = 0;
    }
  }
  _fillAt(ink, pos) {
    const page = this.pages[pos.page], ps = this.pageSizes[pos.page];
    if (!page || !ps) return;
    const g = pageCoreGrid(page, ps.w, ps.h, 0);
    const col = clamp(Math.floor((pos.x - g.ox) / g.cell), 0, g.cols - 1);
    const row = clamp(Math.floor((pos.y - g.oy) / g.cell), 0, g.rows - 1);
    const fillOp = ink.solid ? 1 : 0.34;
    const fillCol = ink.solid ? this._inkColor() : this.color;
    // Cell 连续胶囊模式：单格=圆，同行/同列连续拖动合成为一根长胶囊，跨行/跨列则以跳变前那一格为终点并另起新段
    if (ink.fillMode === 'cell' && ink.cellShape === 'capsule') {
      const seg = ink.capSeg;
      if (seg && seg.page === pos.page && seg.lastC === col && seg.lastR === row) return;
      if (!ink.befores.has(pos.page)) ink.befores.set(pos.page, page.strokes.length);
      if (seg && seg.page === pos.page) {
        let canExtend = false;
        if (seg.axis === null) {
          if (row === seg.r0 && col !== seg.c0) { seg.axis = 'h'; canExtend = true; }
          else if (col === seg.c0 && row !== seg.r0) { seg.axis = 'v'; canExtend = true; }
        } else if (seg.axis === 'h' && row === seg.r0) {
          canExtend = true;
        } else if (seg.axis === 'v' && col === seg.c0) {
          canExtend = true;
        }
        if (canExtend) {
          seg.minC = Math.min(seg.minC, col); seg.maxC = Math.max(seg.maxC, col);
          seg.minR = Math.min(seg.minR, row); seg.maxR = Math.max(seg.maxR, row);
          seg.lastC = col; seg.lastR = row;
          const rx = g.ox + seg.minC * g.cell, ry = g.oy + seg.minR * g.cell;
          const rw = (seg.maxC - seg.minC + 1) * g.cell, rh = (seg.maxR - seg.minR + 1) * g.cell;
          seg.st.rect = [rx, ry, rw, rh];
          seg.st.pts = [[rx, ry + rh * 0.5, 0.5], [rx + rw, ry + rh * 0.5, 0.5]];
          delete seg.st._bb;
          ink.changed = true; ink.dirtyPages.add(pos.page);
          this.renderPage(pos.page);
          return;
        }
      }
      const rx = g.ox + col * g.cell, ry = g.oy + row * g.cell, rw = g.cell, rh = g.cell;
      const actL = pageActiveLayer(page);
      const lid = actL ? actL.id : pageDefaultInkId(page);
      const st = {
        id: strokeId(), tool: 'fill', shape: 'capsule', opacity: fillOp, color: fillCol, width: rh,
        rect: [rx, ry, rw, rh],
        pts: [[rx, ry + rh * 0.5, 0.5], [rx + rw, ry + rh * 0.5, 0.5]],
        layerId: lid
      };
      page.strokes.push(st);
      ink.capSeg = { page: pos.page, axis: null, c0: col, r0: row, minC: col, maxC: col, minR: row, maxR: row, lastC: col, lastR: row, st };
      ink.changed = true; ink.dirtyPages.add(pos.page);
      this.renderPage(pos.page);
      return;
    }
    let rx, ry, rw, rh, key, shape;
    if (ink.fillMode === 'cell') {
      rx = g.ox + col * g.cell; ry = g.oy + row * g.cell; rw = g.cell; rh = g.cell;
      key = pos.page + ':c:' + col + ':' + row;
      shape = ink.cellShape || 'square';
    } else {
      const ls = ensurePageLayers(page);
      const cornL = ls.find(l => l.kind === 'cornell' && l.visible !== false);
      ry = g.oy + row * g.cell; rh = g.cell;
      shape = 'row';
      if (cornL) {
        const cm = cornellGeom(page, cornL, ps.w, ps.h, false);
        const cx = cm.cx, cy = cm.cy;
        if (pos.y >= cy) { rx = g.ox; rw = g.gridW; key = pos.page + ':rs:' + row; }
        else if (pos.x < cx) { rx = g.ox; rw = cx - g.ox; key = pos.page + ':rl:' + row; }
        else { rx = cx; rw = g.x1 - cx; key = pos.page + ':rm:' + row; }
      } else {
        rx = g.ox; rw = g.gridW; key = pos.page + ':r:' + row;
      }
    }
    if (ink.filled.has(key)) return;
    ink.filled.add(key);
    if (!ink.befores.has(pos.page)) ink.befores.set(pos.page, page.strokes.length);
    const actL = pageActiveLayer(page);
    const lid = actL ? actL.id : pageDefaultInkId(page);
    const st = {
      id: strokeId(), tool: 'fill', shape, opacity: fillOp, color: fillCol, width: rh,
      rect: [rx, ry, rw, rh],
      pts: [[rx, ry + rh * 0.5, 0.5], [rx + rw, ry + rh * 0.5, 0.5]],
      layerId: lid
    };
    page.strokes.push(st);
    ink.changed = true;
    ink.dirtyPages.add(pos.page);
    this.renderPage(pos.page);
  }
  _inkMove(e) {
    if (!this.ink || this.ink.id !== e.pointerId) return;
    const ink = this.ink;
    if (ink.tool === 'hlFill') {
      const pos = this._pagePos(e);
      if (pos) this._fillAt(ink, pos);
      return;
    }
    this._ensureStage(ink);
    const pos = this._pagePos(e);
    if (!pos) return;
    // 笔压感瞬时归零多为采样毛刺，跳过避免轮廓塌陷
    if (e.pointerType === 'pen' && e.pressure === 0 && e.buttons) return;
    const pr = ink.capTouch ? 0.5 : (e.pressure || 0);
    const st = this._stageXY(e);
    if (ink.tool === 'eraserPartial' || ink.tool === 'eraserStroke') {
      if (pos.page !== ink.page) { // 橡皮跨页：光标换页，轨迹走舞台坐标逐页擦
        const oldSvg = this.svgEls[ink.page];
        const c = oldSvg && oldSvg.querySelector('.eraser-cursor'); if (c) c.remove();
        ink.page = pos.page;
      }
      ink.eraseTrail.push([st[0], st[1]]);
      ink.pts.push([pos.x, pos.y, pr]);
      this._drawEraserCursor(ink, pos);
      this._scheduleErase(ink);
      return;
    }
    // Causal input damping, in screen units. Never change earlier samples.
    if (ink.tool==='pen' && this.penStab>0 && ink.page===pos.page && ink.spts.length) {
      const prev=ink.spts[ink.spts.length-1], t=e.timeStamp??performance.now();
      const dt=clamp(t-(ink.dampTime??(t-8)),1,48);
      ink.dampTime=t;
      const v=Math.min(3,this.penStab), heavy=Math.max(0,(v-.5)/2.5)**2;
      const dx=st[0]-prev[0],dy=st[1]-prev[1];
      const alpha=Math.max(dt/(dt+10*v+90*heavy),
        1-(1.5+3.5*v+36*heavy)/Math.max(.001,Math.hypot(dx,dy)*this.scale));
      pos.x-=dx*(1-alpha); pos.y-=dy*(1-alpha);
      st[0]-=dx*(1-alpha); st[1]-=dy*(1-alpha);
    }
    // 笔/荧光笔：跨页切分（一次跳多页时中间页补一段直线，逐页推进）
    let guard = 0;
    while (pos.page !== ink.page && guard++ < 8) {
      const a = ink.spts[ink.spts.length - 1]; if (!a) break;
      const stepPg = pos.page > ink.page ? 1 : -1;
      const by = (this.pageTops[ink.page] + this.pageSizes[ink.page].h + this.pageTops[ink.page + stepPg]) / 2;
      const dy = st[1] - a[1];
      const t = dy !== 0 ? clamp((by - a[1]) / dy, 0, 1) : 0;
      const cross = [a[0] + (st[0] - a[0]) * t, by, a[2] + (pr - a[2]) * t];
      ink.pts.push(this._toPage(ink.page, cross[0], cross[1], cross[2]));
      ink.spts.push(cross);
      ink.doneSegs.push({ page: ink.page, pts: ink.pts });
      const doneSvg = this.svgEls[ink.page];
      const dt = doneSvg && doneSvg.querySelector('.temp-stroke');
      if (dt) {
        dt.innerHTML = strokeSvg({ tool: ink.tool, color: ink.tool === 'pen' ? this._inkColor() : this.color, width: this.size, pts: ink.pts, cont: ink.doneSegs.length > 1 });
        dt.setAttribute('class', 'seg-done');
      }
      ink.page += stepPg;
      ink.pts = [this._toPage(ink.page, cross[0], cross[1], cross[2])];
      ink._preS = -1; ink._preD = null;
    }
    ink.spts.push([st[0], st[1], pr]);
    ink.pts.push([pos.x, pos.y, pr]);
    this._drawTemp(ink);
  }
  _drawTemp(ink) {
    // 混合节流（v0.59.0）：距上次渲染已 ≥18ms 就同步渲染（省掉等帧的延迟），
    // 否则才排到下一动画帧——高频合并事件仍合批，不逐点重算。
    const now = performance.now();
    if (!this._tempRaf && now - (this._liveTs || 0) >= 18) { this._liveTs = now; this._renderLive(ink); return; }
    if (this._tempRaf) return;
    this._tempRaf = requestAnimationFrame(() => {
      this._tempRaf = null;
      if (!this.ink || this.ink !== ink) return;
      this._liveTs = performance.now();
      this._renderLive(ink);
    });
  }
  /* ---- live 墨迹覆盖层（v0.60.0）----
     书写中的墨迹画在舞台上方的两块全屏 Canvas 上（舞台坐标），不进页面
     SVG：页面越重（长 MD、满页笔迹）SVG 每帧重绘越贵，实测同笔帧间隔被
     拖到 16ms 均值（构建本身仅 0.1ms）。Canvas 与页面 DOM 解耦后，live
     帧成本只剩尾段轮廓填充。下层攒冻结块（永不整屏重画）、上层每帧只画
     活动尾；落笔结算仍走原 SVG 同帧替换，几何公式与 final 完全一致。 */
  _liveEnsure() {
    if (this._ovOff) return false;
    try {
      if (!this._ovA) {
        const mk = z => { const c = document.createElement('canvas'); c.style.cssText = 'position:absolute;inset:0;pointer-events:none;z-index:' + z + ';'; this.wrap.appendChild(c); return c; };
        this._ovA = mk(6); this._ovB = mk(7);
        this._ovX = this._ovA.getContext('2d'); this._ovY = this._ovB.getContext('2d');
        if (!this._ovX || !this._ovY) { this._ovOff = true; return false; }
      }
      const w = this.wrap.clientWidth, h = this.wrap.clientHeight, dpr = Math.min(window.devicePixelRatio || 1, 2);
      if (!w || !h) return false;
      for (const c of [this._ovA, this._ovB]) {
        const W = Math.round(w * dpr), H = Math.round(h * dpr);
        if (c.width !== W || c.height !== H) { c.width = W; c.height = H; c.style.width = w + 'px'; c.style.height = h + 'px'; }
      }
      this._ovDpr = dpr;
      return true;
    } catch (e) { this._ovOff = true; return false; }
  }
  _liveXform(ctx) { const d = this._ovDpr || 1; ctx.setTransform(d * this.scale, 0, 0, d * this.scale, d * this.tx, d * this.ty); }
  _liveClear() {
    // 本函数在 _up 结算途中被调用，绝不能抛错中断结算（v0.67.4 教训：
    // setTransform 只给 4 个参数会触发 DOMMatrixInit 重载抛 TypeError，
    // 曾导致高光笔后所有笔迹结算半途死、数据永不落库）
    try {
      if (!this._ovA) return;
      for (const ctx of [this._ovX, this._ovY]) { if (!ctx) continue; ctx.setTransform(1, 0, 0, 1, 0, 0); ctx.clearRect(0, 0, this._ovA.width, this._ovA.height); }
      if (this.ink) { this.ink._chunkDs = null; this.ink._cvSeg = 0; }
    } catch (e) { try { window.__ovErr = String(e && e.message || e); } catch (e2) {} }
  }
  _liveRepaint() {
    if (!this._ovA || !this.ink || !this.ink._chunkDs || !this.ink._chunkDs.length) return;
    const ctx = this._ovX;
    ctx.setTransform(1, 0, 0, 1, 0, 0); ctx.clearRect(0, 0, this._ovA.width, this._ovA.height);
    this._liveXform(ctx); ctx.fillStyle = window.__adaptInkColor ? window.__adaptInkColor(this._inkColor()) : this._inkColor();
    for (const d of this.ink._chunkDs) { try { ctx.fill(new Path2D(d)); } catch (e) {} }
  }
  _sweepTemps() {
    // 无活动笔迹时残留的 .temp-stroke 必是陈旧预览层（数据只存 pages[].strokes，
    // temp 层永远只是活笔迹预览）。留着它，_renderLive/_up 的 querySelector
    // 可能取到旧层：新笔迹画进旧层、结算 innerHTML 时把上一笔一起覆写掉
    // （症状：用过荧光笔后普通笔只剩最后一笔）。落笔前清掉，零风险。
    try {
      let n = 0;
      for (const svg of this.svgEls) { if (!svg) continue; svg.querySelectorAll('.temp-stroke').forEach(el => { el.remove(); n++; }); }
      if (n) window.__sweptTemps = (window.__sweptTemps || 0) + n;
    } catch (e) {}
  }
  _liveEnsureTemp(ink) {
    const svg = this.svgEls[ink.page];
    if (svg && !svg.querySelector('.temp-stroke')) {
      const t = document.createElementNS('http://www.w3.org/2000/svg', 'g');
      t.setAttribute('class', 'temp-stroke');
      svg.appendChild(t);
    }
  }
  _renderLiveOv(ink) {
    const _t0 = performance.now();
    const y = this._ovY;
    y.setTransform(1, 0, 0, 1, 0, 0); y.clearRect(0, 0, this._ovB.width, this._ovB.height);
    this._liveXform(y);
    let _bms = 0, g = null;
    if (ink.tool === 'highlighter') {
      const pts = ink.spts;
      if (pts && pts.length) {
        /* live 与 final 同一几何（v1.8.30）：填充 strokePathD 的恒宽轮廓；
           multiply 靠覆盖层 canvas 元素自身的 mix-blend-mode 与页面混合（与最终 SVG 一致） */
        if (this._ovB) this._ovB.style.mixBlendMode = 'multiply';
        y.globalAlpha = 0.5; y.fillStyle = this.color;
        let filled = false;
        if (pts.length >= 2) {
          try {
            const d = strokePathD({ tool: 'highlighter', color: this.color, width: this.size, pts });
            if (d) { y.fill(new Path2D(d)); filled = true; }
          } catch (e) {}
        }
        if (!filled) {
          if (pts.length === 1) { y.beginPath(); y.arc(pts[0][0], pts[0][1], this.size / 2, 0, 6.284); y.fill(); }
          else {
            y.strokeStyle = this.color; y.lineWidth = this.size; y.lineCap = 'round'; y.lineJoin = 'round';
            y.beginPath();
            pts.forEach((p, i) => i ? y.lineTo(p[0], p[1]) : y.moveTo(p[0], p[1]));
            y.stroke();
          }
        }
        y.globalAlpha = 1;
      }
    } else {
      if (this._ovB && this._ovB.style.mixBlendMode) this._ovB.style.mixBlendMode = '';
      const stroke = { tool: 'pen', color: this._inkColor(), width: this.size, pts: ink.spts, pf: this._penFeel() };
      const _bt = performance.now();
      g = buildStrokeGeometryInc(stroke, ink._giOv || (ink._giOv = {}));
      _bms = performance.now() - _bt;
      if (g) {
        const n = g.pts.length, total = g.cum[n - 1] || 0;
        const rp = ink.spts;
        const lastSeg = rp.length >= 2 ? Math.hypot(rp[rp.length - 1][0] - rp[rp.length - 2][0], rp[rp.length - 1][1] - rp[rp.length - 2][1]) : 0;
        const freezeDist = Math.max(34, lastSeg * 1.3 + 18);
        let s = n - 1;
        while (s > 0 && g.cum[s] > total - freezeDist) s--;
        if (!ink._chunkDs) { ink._chunkDs = []; ink._cvSeg = 0; }
        const CHUNK = 140;
        while (s - ink._cvSeg > CHUNK + 24) {
          const cut = ink._cvSeg + CHUNK;
          const d = outlinePath(g, ink._cvSeg, cut, 4);
          if (d) { ink._chunkDs.push(d); const x = this._ovX; this._liveXform(x); x.fillStyle = window.__adaptInkColor ? window.__adaptInkColor(stroke.color) : stroke.color; try { x.fill(new Path2D(d)); } catch (e) {} }
          ink._cvSeg = cut - 2;
        }
        const dTail = outlinePath(g, ink._cvSeg, n - 1, 4);
        if (dTail) { y.fillStyle = window.__adaptInkColor ? window.__adaptInkColor(stroke.color) : stroke.color; try { y.fill(new Path2D(dTail)); } catch (e) {} }
      }
    }
    const _bp = window.__inkPerf || (window.__inkPerf = { n: 0, buildAvg: 0, buildMax: 0, gn: 0, gapAvg: 0, gapMax: 0, over17: 0, over34: 0, strokes: 0, raw: 0, rawMax: 0 });
    const _gap = _t0 - (this._livePrev || _t0);
    _bp.n++; _bp.buildAvg += (_bms - _bp.buildAvg) / _bp.n; _bp.buildMax = Math.max(_bp.buildMax, _bms);
    if (this._livePrev && _bp.ink === ink && _gap <= 300) { _bp.gn++; _bp.gapAvg += (_gap - _bp.gapAvg) / _bp.gn; _bp.gapMax = Math.max(_bp.gapMax, _gap); if (_gap > 17) _bp.over17++; if (_gap > 34) _bp.over34++; }
    else if (this._livePrev) _bp.strokes++;
    _bp.ink = ink; _bp.raw = ink.spts.length; _bp.rawMax = Math.max(_bp.rawMax, ink.spts.length); _bp.frz = g && g._frz || 0; _bp.tot = g && g._tot || 0;
    _bp.stab = this._penFeel().s; _bp.ov = 1;
    const _oms = performance.now() - _t0;
    _bp.ovAvg = _bp.ovAvg ? _bp.ovAvg + (_oms - _bp.ovAvg) / _bp.n : _oms; _bp.ovMax = Math.max(_bp.ovMax || 0, _oms);
    this._livePrev = _t0;
  }
  /* 印章式 live（v0.62.0，stab=0 专用）：每段墨只画一次、永不重绘。
     旧 live 的黏稠感来自笔尖活动尾每帧按样条重算——已写出的墨还在
     笔尖后面变形、追赶。印章法把新采样段逐段以圆头线段落进 temp 组，
     落下即定型，与 FreeNotes 的落笔即所得同理；半径公式与定型几何
     同源（压感曲线 + 起笔收尖），抬笔结算只换边缘、中心线不动。 */
  /* 几何 live（v0.66.0，stab=0 专用；与 Wind 议定、FreeNotes 录屏佐证）：
     单一表示——书写用的就是定型几何本身，不再有印章第二质感。
     stab=0 几何前缀稳定：已提交的定型块（带 4 点前视）与最终成品
     逐字一致、永不重算；未定型尾压到约 8-14 单位（2-3 个采样点），
     藏在笔尖下；笔尖正下方垫同半径圆点，墨始终贴尖。抬笔结算只剩
     尾巴归位。FreeNotes 逐帧实测：落墨零回改——本方案对齐该性质。 */
  _renderLiveGeo(ink, temp) {
    const _pt0 = performance.now();
    if (ink._gtEl !== temp) {
      ink._gtEl = temp; temp.innerHTML = '';
      ink._gChunk = 0; ink._paEl = null; ink._dotEl = null;
    }
    const NS = 'http://www.w3.org/2000/svg';
    const pts = ink.pts, pf = this._penFeel(), lc = window.__adaptInkColor ? window.__adaptInkColor(this._inkColor()) : this._inkColor();
    const cont = (ink.doneSegs && ink.doneSegs.length > 0);
    const stroke = { tool: 'pen', color: lc, width: this.size, pts, pf, cont };
    const g = buildStrokeGeometry(stroke);
    if (!ink._paEl) {
      ink._paEl = document.createElementNS(NS, 'path'); ink._paEl.setAttribute('class', 'lp-a');
      ink._dotEl = document.createElementNS(NS, 'circle'); ink._dotEl.setAttribute('class', 'lp-dot');
      temp.appendChild(ink._paEl); temp.appendChild(ink._dotEl);
    }
    ink._paEl.setAttribute('fill', lc); ink._dotEl.setAttribute('fill', lc);
    if (g) {
      const n = g.pts.length, total = g.cum[n - 1] || 0;
      const lastSeg = pts.length >= 2 ? Math.hypot(pts[pts.length - 1][0] - pts[pts.length - 2][0], pts[pts.length - 1][1] - pts[pts.length - 2][1]) : 0;
      const freezeDist = clamp(lastSeg * 0.9 + 6, 8, 14);
      let freezeIdx = 0;
      while (freezeIdx < n - 1 && g.cum[freezeIdx + 1] <= total - freezeDist) freezeIdx++;
      while (freezeIdx - ink._gChunk >= 40) {
        const cut = ink._gChunk + 40;
        const d = outlinePath(g, ink._gChunk, Math.min(cut + 4, n - 1), 4);
        if (d) {
          const el = document.createElementNS(NS, 'path');
          el.setAttribute('d', d); el.setAttribute('fill', lc); el.setAttribute('class', 'lp-c');
          temp.insertBefore(el, ink._paEl);
        }
        ink._gChunk = cut;
      }
      const dA = outlinePath(g, Math.max(0, ink._gChunk - 2), n - 1, 4);
      if (dA) ink._paEl.setAttribute('d', dA); else ink._paEl.removeAttribute('d');
      const lp = pts[pts.length - 1];
      const lr = g.radii && g.radii.length ? g.radii[g.radii.length - 1] : this.size / 2;
      ink._dotEl.setAttribute('cx', lp[0]); ink._dotEl.setAttribute('cy', lp[1]);
      ink._dotEl.setAttribute('r', lr.toFixed(4));
    }
    const _bp = window.__inkPerf || (window.__inkPerf = { n: 0, buildAvg: 0, buildMax: 0, gn: 0, gapAvg: 0, gapMax: 0, over17: 0, over34: 0, strokes: 0, raw: 0, rawMax: 0 });
    const _bms = performance.now() - _pt0, _gap = _pt0 - (this._livePrev || _pt0);
    _bp.n++; _bp.buildAvg += (_bms - _bp.buildAvg) / _bp.n; _bp.buildMax = Math.max(_bp.buildMax, _bms);
    if (this._livePrev && _bp.ink === ink && _gap <= 300) { _bp.gn++; _bp.gapAvg += (_gap - _bp.gapAvg) / _bp.gn; _bp.gapMax = Math.max(_bp.gapMax, _gap); if (_gap > 17) _bp.over17++; if (_gap > 34) _bp.over34++; }
    else if (this._livePrev) _bp.strokes++;
    _bp.ink = ink; _bp.raw = pts.length; _bp.rawMax = Math.max(_bp.rawMax, pts.length); _bp.stab = pf.s; _bp.geo = 1;
    this._livePrev = _pt0;
  }
  _renderLive(ink) {
    if (!ink._phMarked) { ink._phMarked = 1; if (this.scale >= 3) this._noteZoomState('w'); }
    if (ink.tool === 'highlighter' && !this._ovOff && this._liveEnsure()) {
      try { this._liveEnsureTemp(ink); this._renderLiveOv(ink); return; }
      catch (e) { this._ovOff = true; window.__ovErr = String(e && e.message || e) + ' | ' + String(e && e.stack || '').split('\n')[1]; this._liveClear(); }
    }
    /* 高缩放书写保护（v1.8.18）：scale≥3 时 pen 强制走覆盖层 live——书写中每帧
       改页面 SVG 会让整页笔迹在高 rasterScale 下反复重栅格化，联想小新 Pro GT
       实测「放大→写字→卡→闪退」；覆盖层帧成本与缩放无关。notes.ovPen='0'
       可显式关掉此保护；='1' 则全倍数走覆盖层（旧的自选行为） */
    if (ink.tool === 'pen' && !this._ovOff && localStorage.getItem('notes.ovPen') !== '0' && (localStorage.getItem('notes.ovPen') === '1' || this.scale >= 3) && this._liveEnsure()) {
      try { this._liveEnsureTemp(ink); this._renderLiveOv(ink); return; }
      catch (e) { this._ovOff = true; window.__ovErr = String(e && e.message || e) + ' | ' + String(e && e.stack || '').split('\n')[1]; this._liveClear(); }
    }
    const svg = this.svgEls[ink.page];
    let temp = svg.querySelector('.temp-stroke');
    if (!temp) {
      temp = document.createElementNS('http://www.w3.org/2000/svg', 'g');
      temp.setAttribute('class', 'temp-stroke');
      svg.appendChild(temp);
    }
    if (ink.tool === 'pen' && (this._penFeel().s || 0) <= 0) { this._renderLiveGeo(ink, temp); return; }
    const stroke = { tool: ink.tool, color: ink.tool === 'pen' ? this._inkColor() : this.color, width: this.size, pts: ink.pts, pf: this._penFeel() };
    const _pt0 = performance.now();
    if (ink.tool !== 'pen') { // 荧光笔半透明且一般较短，保持整笔渲染
      temp.innerHTML = strokeSvg(stroke);
      ink._preS = -1; ink._preD = null;
      return;
    }
    // 笔：冻结前缀 + 活动尾。笔尖后方一段距离以外的几何渲染一次就不再重算，
    // 已写部分形状彻底冻结；尾段与前缀重叠 4 个几何点、同色覆盖，接缝不可见。
    // 冻结距离随末段原始采样间距放大：样条重构里新点只影响它前一段曲线，
    // 写得快时那一段很长，冻结线必须退到它后面，否则前缀会被新点改形。
    let pa = temp.querySelector('.lp-a'), pb = temp.querySelector('.lp-b');
    if (!pa || !pb || ink._tempEl !== temp) {
      temp.innerHTML = '';
      pa = document.createElementNS('http://www.w3.org/2000/svg', 'path');
      pa.setAttribute('class', 'lp-a');
      pb = document.createElementNS('http://www.w3.org/2000/svg', 'path');
      pb.setAttribute('class', 'lp-b');
      temp.appendChild(pa); temp.appendChild(pb);
      ink._tempEl = temp; ink._segStart = 0; ink._preS = -1; ink._preD = null;
    }
    const lc = window.__adaptInkColor ? window.__adaptInkColor(this._inkColor()) : this._inkColor();
    pa.setAttribute('fill', lc);
    pb.setAttribute('fill', lc);
    const g = buildStrokeGeometryInc(stroke, ink._giTmp || (ink._giTmp = {}));
    { const _bp = window.__inkPerf || (window.__inkPerf = { n: 0, buildAvg: 0, buildMax: 0, gn: 0, gapAvg: 0, gapMax: 0, over17: 0, over34: 0, strokes: 0, raw: 0, rawMax: 0 });
      const _bms = performance.now() - _pt0, _gap = _pt0 - (this._livePrev || _pt0);
      _bp.n++; _bp.buildAvg += (_bms - _bp.buildAvg) / _bp.n; _bp.buildMax = Math.max(_bp.buildMax, _bms);
      if (this._livePrev && _bp.ink === ink && _gap <= 300) { _bp.gn++; _bp.gapAvg += (_gap - _bp.gapAvg) / _bp.gn; _bp.gapMax = Math.max(_bp.gapMax, _gap); if (_gap > 17) _bp.over17++; if (_gap > 34) _bp.over34++; }
      else if (this._livePrev) _bp.strokes++;
      _bp.ink = ink; _bp.raw = ink.pts.length; _bp.rawMax = Math.max(_bp.rawMax, ink.pts.length); _bp.stab = stroke.pf ? stroke.pf.s : 1; _bp.frz = g && g._frz || 0; _bp.tot = g && g._tot || 0; this._livePrev = _pt0; }
    if (!g) return;
    const n = g.pts.length, total = g.cum[n - 1] || 0;
    const rp = this.ink.pts;
    const lastSeg = rp.length >= 2
      ? Math.hypot(rp[rp.length - 1][0] - rp[rp.length - 2][0], rp[rp.length - 1][1] - rp[rp.length - 2][1])
      : 0;
    const freezeDist = Math.max(34, lastSeg * 1.3 + 18);
    let s = n - 1;
    while (s > 0 && g.cum[s] > total - freezeDist) s--;
    /* 冻结前缀分块（v0.59.0）：前缀每攒满约 140 个几何点就切成一块不可变
       path 落盘，之后永不重写——旧实现每帧把整段前缀的 path 字符串重算重设，
       浏览器被迫整段重解析重栅格化，笔画越长越卡。块界与活动段重叠 2 点、
       同色覆盖，接缝与原单 path 切片同理不可见（outlinePath 切片本就可拼）。 */
    const CHUNK = 140;
    while (s - (ink._segStart || 0) > CHUNK + 24) {
      const cut = (ink._segStart || 0) + CHUNK;
      const cp = document.createElementNS('http://www.w3.org/2000/svg', 'path');
      cp.setAttribute('class', 'lp-c');
      cp.setAttribute('fill', lc);
      cp.setAttribute('d', outlinePath(g, ink._segStart || 0, cut, 4) || 'M0 0');
      temp.insertBefore(cp, pa);
      ink._segStart = cut - 2;
      ink._preS = -1; ink._preD = null;
    }
    if (ink._preS !== s) {
      ink._preD = s > (ink._segStart || 0) ? outlinePath(g, ink._segStart || 0, Math.min(s + 2, n - 1), 4) : '';
      ink._preS = s;
    }
    pa.setAttribute('d', ink._preD || 'M0 0');
    pb.setAttribute('d', outlinePath(g, Math.max(ink._segStart || 0, s - 2), n - 1, 4) || 'M0 0');
  }
  /* 橡皮光标（复刻原版）：笔尖处一个白圈，半径即橡皮半径，所到之处
     白圈盖住笔迹预览擦除范围；不画任何轨迹。更新只是改两个属性，零负担。 */
  _drawEraserCursor(ink, pos) {
    const svg = this.svgEls[ink.page];
    let c = svg.querySelector('.eraser-cursor');
    if (!c) {
      c = document.createElementNS('http://www.w3.org/2000/svg', 'circle');
      c.setAttribute('class', 'eraser-cursor');
      c.setAttribute('vector-effect', 'non-scaling-stroke');
      svg.appendChild(c);
    }
    c.setAttribute('cx', pos.x); c.setAttribute('cy', pos.y);
    c.setAttribute('r', this.size / 2);
  }
  /* 一段橡皮扫掠（胶囊 a→b）的切分/命中处理，返回是否有改动（不负责重绘）。
     每笔先做包围盒快速拒绝：页面笔迹多时，绝大多数笔根本不在橡皮附近，
     逐点测距才是延迟主因。 */
  _eraseSegment(ink, pageIdx, a, b) {
    const page = this.pages[pageIdx];
    const radius = this.size / 2;
    const activeL = pageActiveLayer(page);
    const defInk = pageDefaultInkId(page);
    const targetLid = activeL ? activeL.id : defInk;
    let changed = false;
    // 若当前激活层为纹样/康奈尔层：记录擦除蒙版轨迹，实现纹样局部精准擦除
    if (activeL && activeL.visible !== false && (activeL.kind === 'lines-h' || activeL.kind === 'lines-v' || activeL.kind === 'dots' || activeL.kind === 'cornell')) {
      if (!activeL.erases) activeL.erases = [];
      if (!ink._patEraseMap) ink._patEraseMap = new Map();
      const key = pageIdx + ':' + activeL.id;
      let er = ink._patEraseMap.get(key);
      if (!er) {
        er = { r: radius, pts: [[a[0], a[1]]] };
        activeL.erases.push(er);
        ink._patEraseMap.set(key, er);
      }
      const lp = er.pts[er.pts.length - 1];
      if (!lp || dist(b[0], b[1], lp[0], lp[1]) >= 1.5) er.pts.push([b[0], b[1]]);
      changed = true; ink.changed = true;
    }
    const whole=ink.tool==='eraserStroke', out=[];
    let hull;
    for(const st of page.strokes) {
      if((st.layerId||defInk)!==targetLid || !this._capsuleNearBBox(st,a,b,radius+st.width/2)){
        out.push(st);continue;
      }
      try {
        hull ||= eraserHull(a,b,radius);
        const pieces=clipInk(st,hull,whole);
        if(pieces===null) out.push(st);
        else {changed=true;for(const frag of pieces)out.push(frag);}
      } catch(err) {
        out.push(st);
        if(!ink.clipFailed){ink.clipFailed=true;window.__clipFailures=(window.__clipFailures||0)+1;}
      }
    }
    if(changed){page.strokes=out;ink.changed=true;}
    return changed;
  }
  _capsuleNearBBox(st, a, b, rr) {
    const bb = strokeBBox(st);
    return !(bb[2] < Math.min(a[0], b[0]) - rr || bb[0] > Math.max(a[0], b[0]) + rr ||
             bb[3] < Math.min(a[1], b[1]) - rr || bb[1] > Math.max(a[1], b[1]) + rr);
  }
  _eraseAt(pos) {
    // 落下即擦（单点圆），不等动画帧，保证点擦即时响应
    const ink = this.ink; if (!ink) return;
    this._ensureStage(ink);
    const pt = [pos.x, pos.y];
    if (this._eraseOn(ink, pos.page, pt, pt)) this.renderPage(pos.page);
    ink._eraseIdx = ink.eraseTrail.length - 1;
  }
  /* 在指定页上擦一段：首次碰某页先存该页快照（撤销用），擦动了就登记待重绘/待提交 */
  _eraseOn(ink, page, a, b) {
    if (!ink.befores) ink.befores = new Map();
    if (!ink.befores.has(page)) ink.befores.set(page, page === ink.startPage ? ink.before : this._eraseBefore(page));
    if (!this._eraseSegment(ink, page, a, b)) return false;
    (ink.dirtyPages || (ink.dirtyPages = new Set())).add(page);
    (ink.dirtyAll || (ink.dirtyAll = new Set())).add(page);
    return true;
  }
  /* 舞台坐标的一小段橡皮轨迹：按页界（gap 中点）切开，逐页擦 */
  _eraseStageSeg(ink, a, b) {
    let pa = this._pageAtY(a[1]);
    const pb = this._pageAtY(b[1]);
    let cur = a;
    let guard = 0;
    while (pa !== pb && guard++ < 8) {
      const stepPg = pb > pa ? 1 : -1;
      const by = (this.pageTops[pa] + this.pageSizes[pa].h + this.pageTops[pa + stepPg]) / 2;
      const dy = b[1] - cur[1];
      const t = dy !== 0 ? clamp((by - cur[1]) / dy, 0, 1) : 0;
      const cross = [cur[0] + (b[0] - cur[0]) * t, by];
      this._eraseOn(ink, pa, this._toPage(pa, cur[0], cur[1], 0), this._toPage(pa, cross[0], cross[1], 0));
      cur = cross; pa += stepPg;
    }
    this._eraseOn(ink, pb, this._toPage(pb, cur[0], cur[1], 0), this._toPage(pb, b[0], b[1], 0));
  }
  /* 移动中的擦除攒到动画帧批量处理：120Hz 采样逐个事件全量切分+整页重绘
     必然积压成肉眼可见的延迟；按帧处理时轨迹分段一个不落，切分几何与逐个
     事件处理等价（胶囊逐段扫掠），但重绘每帧最多一次。 */
  _scheduleErase(ink) {
    if (this._eraseRaf) return;
    this._eraseRaf = requestAnimationFrame(() => {
      this._eraseRaf = null;
      if (this.ink !== ink) return;
      this._flushErase(ink);
    });
  }
  _flushErase(ink) {
    const trail = ink.eraseTrail; // 舞台坐标（v0.23.0 起），逐段按页界切开擦
    let idx = ink._eraseIdx == null ? 0 : ink._eraseIdx;
    for (; idx < trail.length - 1; idx++) {
      this._eraseStageSeg(ink, trail[idx], trail[idx + 1]);
    }
    ink._eraseIdx = trail.length - 1;
    if (ink.dirtyPages && ink.dirtyPages.size) {
      for (const j of ink.dirtyPages) this.renderPage(j);
      ink.dirtyPages.clear();
      // 整页重绘会清掉光标元素，按轨迹末点补回来（抬笔流程随后会统一移除）
      const last = trail[trail.length - 1];
      if (last && this.ink === ink) { const lp = this._toPage(ink.page, last[0], last[1], 0); this._drawEraserCursor(ink, { x: lp[0], y: lp[1] }); }
    }
  }
  /* 笔迹是否被橡皮扫掠胶囊（a→b）碰到：任一笔段与橡皮段的线段距离 ≤ rr */
  _strokeSwept(st, a, b, rr) {
    if (st.pts.length === 1) return distToSeg(st.pts[0][0], st.pts[0][1], a[0], a[1], b[0], b[1]) <= rr;
    for (let i = 1; i < st.pts.length; i++) {
      if (segSegDist(st.pts[i - 1], st.pts[i], a, b) <= rr) return true;
    }
    return false;
  }

  _migrateBlockDrag(d, pos) {
    const from = d.page, to = pos.page;
    const srcBlocks = this.pages[from].blocks || [];
    const idx = srcBlocks.findIndex(b => b.id === d.blkId);
    if (idx < 0) return;
    const blk = srcBlocks[idx];
    if (!d.befores) d.befores = { [from]: d.before };
    if (!(to in d.befores)) d.befores[to] = this._snap(to);
    srcBlocks.splice(idx, 1);
    const ps = this.pageSizes[to];
    if (blk.w > ps.w) { const k = ps.w / blk.w; blk.w = ps.w; blk.h = Math.max(10, blk.h * k); }
    blk.x = clamp(pos.x - d.dx, 0, Math.max(0, ps.w - blk.w));
    blk.y = clamp(pos.y - d.dy, 0, Math.max(0, ps.h - blk.h));
    (this.pages[to].blocks = this.pages[to].blocks || []).push(blk);
    d.page = to;
    if (this.blockSel && this.blockSel.id === blk.id) this.blockSel.page = to;
    d.moved = true;
    this.renderBlocks(from);
    this.renderBlocks(to);
  }
  /* 左下边缘磁力吸附（v1.8.182）：以块的左边缘和下边缘吸附核心底层格线，并绘轻细对齐引导线 */
  _snapLeftBottom(pageIdx, x, y, w, h) {
    if (!this.snapEnabled) return { x, y, sx: null, sy: null };
    const page = this.pages[pageIdx], ps = this.pageSizes[pageIdx];
    if (!page || !ps) return { x, y, sx: null, sy: null };
    const g = pageCoreGrid(page, ps.w, ps.h, 0);
    const tol = Math.min(12, 8 / Math.max(0.25, this.scale || 1));
    let nx = x, ny = y, sx = null, sy = null;
    const ci = clamp(Math.round((x - g.ox) / g.cell), 0, g.cols);
    const gx = g.ox + ci * g.cell;
    if (Math.abs(x - gx) <= tol) { nx = gx; sx = gx; }
    const by = y + h;
    const ri = clamp(Math.round((by - g.oy) / g.cell), 0, g.rows);
    const gy = g.oy + ri * g.cell;
    if (Math.abs(by - gy) <= tol) { ny = gy - h; sy = gy; }
    return { x: nx, y: ny, sx, sy };
  }
  _clearSnapGuides() {
    for (const svg of this.svgEls || []) {
      if (!svg) continue;
      svg.querySelectorAll('.snap-guide').forEach(el => el.remove());
    }
  }
  _drawSnapGuides(pageIdx, sx, sy) {
    this._clearSnapGuides();
    if (sx == null && sy == null) return;
    const svg = this.svgEls[pageIdx], ps = this.pageSizes[pageIdx];
    if (!svg || !ps) return;
    const ns = 'http://www.w3.org/2000/svg';
    if (sx != null) {
      const l = document.createElementNS(ns, 'line');
      l.setAttribute('class', 'snap-guide');
      l.setAttribute('x1', sx); l.setAttribute('y1', 0); l.setAttribute('x2', sx); l.setAttribute('y2', ps.h);
      svg.appendChild(l);
    }
    if (sy != null) {
      const l = document.createElementNS(ns, 'line');
      l.setAttribute('class', 'snap-guide');
      l.setAttribute('x1', 0); l.setAttribute('y1', sy); l.setAttribute('x2', ps.w); l.setAttribute('y2', sy);
      svg.appendChild(l);
    }
  }
  _blockDragMove(e) {
    const d = this.blockDrag; if (!d) return;
    const pos = this._pagePos(e); if (!pos) return;
    if (d.mode === 'move' && pos.page !== d.page) this._migrateBlockDrag(d, pos);
    if (pos.page !== d.page) return;
    const blk = (this.pages[d.page].blocks || []).find(b => b.id === d.blkId); if (!blk) return;
    const ps = this.pageSizes[d.page];
    if (d.mode === 'view') {
      const f = 2 * (blk.view || 10) / blk.w;
      const ncx = d.cx0 - (pos.x - d.sx) * f;
      const ncy = d.cy0 + (pos.y - d.sy) * f;
      if (ncx !== blk.cx || ncy !== blk.cy) { blk.cx = ncx; blk.cy = ncy; d.moved = true; this.renderBlocks(d.page); }
    } else if (d.mode === 'move') {
      const rawX = clamp(pos.x - d.dx, 0, ps.w - blk.w);
      const rawY = clamp(pos.y - d.dy, 0, ps.h - blk.h);
      const sn = this._snapLeftBottom(d.page, rawX, rawY, blk.w, blk.h);
      const nx = clamp(sn.x, 0, ps.w - blk.w), ny = clamp(sn.y, 0, ps.h - blk.h);
      this._drawSnapGuides(d.page, sn.sx, sn.sy);
      if (nx !== blk.x || ny !== blk.y) { blk.x = nx; blk.y = ny; d.moved = true; this.renderBlocks(d.page); }
    } else if (blk.type === 'shape') {
      let nw = clamp(pos.x - d.ax, 12, ps.w - d.ax);
      let nh = clamp(pos.y - d.ay, 12, ps.h - d.ay);
      let sx = null, sy = null;
      if (this.snapEnabled) {
        const g = pageCoreGrid(this.pages[d.page], ps.w, ps.h, 0);
        const tol = Math.min(12, 8 / Math.max(0.25, this.scale || 1));
        const rx = d.ax + nw, ci = clamp(Math.round((rx - g.ox) / g.cell), 0, g.cols), gx = g.ox + ci * g.cell;
        if (Math.abs(rx - gx) <= tol && gx - d.ax >= 12) { nw = gx - d.ax; sx = gx; }
        const by = d.ay + nh, ri = clamp(Math.round((by - g.oy) / g.cell), 0, g.rows), gy = g.oy + ri * g.cell;
        if (Math.abs(by - gy) <= tol && gy - d.ay >= 12) { nh = gy - d.ay; sy = gy; }
      }
      this._drawSnapGuides(d.page, sx, sy);
      if (nw !== blk.w || nh !== blk.h) { blk.w = nw; blk.h = nh; d.moved = true; this.renderBlocks(d.page); }
    } else {
      const k = clamp(dist(pos.x, pos.y, d.ax, d.ay) / d.d0, 0.15, 6);
      let nw = clamp(d.orig.w * k, 24, ps.w - d.orig.x);
      let nh = nw * d.orig.h / d.orig.w;
      if (d.orig.y + nh > ps.h) { nh = ps.h - d.orig.y; nw = nh * d.orig.w / d.orig.h; }
      if (nw !== blk.w || nh !== blk.h) { blk.w = nw; blk.h = nh; d.moved = true; this.renderBlocks(d.page); }
    }
  }

  /* 已选中块时的落笔分派：压中手柄=缩放、压中块身=移动（返回 true 表示已消费）；
     压在块外先取消选中、再走正常工具流程。 */
  _blockPress(e, pos) {
    if (!this.blockSel || this.blockSel.page !== pos.page) return false;
    const blk = (this.pages[pos.page].blocks || []).find(b => b.id === this.blockSel.id);
    if (!blk) { this._setBlockSel(null); return false; }
    const handleHit = Math.min(26 / this.scale + 6, Math.min(blk.w, blk.h) * 0.42);
    if (dist(pos.x, pos.y, blk.x + blk.w, blk.y + blk.h) <= handleHit) {
      this.blockDrag = { mode: 'resize', id: e.pointerId, page: pos.page, blkId: blk.id,
        ax: blk.x, ay: blk.y, d0: Math.max(dist(pos.x, pos.y, blk.x, blk.y), 1),
        orig: { x: blk.x, y: blk.y, w: blk.w, h: blk.h }, before: this._snap(pos.page), moved: false };
      return true;
    }
    const pad = 5 / this.scale + 2;
    if (pos.x >= blk.x - pad && pos.x <= blk.x + blk.w + pad && pos.y >= blk.y - pad && pos.y <= blk.y + blk.h + pad) {
      if (blk.type === 'graph') {
        const band = 14 / this.scale + 4;
        const relX = pos.x - blk.x, relY = pos.y - blk.y;
        const nearEdge = relX < band || relY < band || relX > blk.w - band || relY > blk.h - band;
        if (!nearEdge) {
          this.blockDrag = { mode: 'view', id: e.pointerId, page: pos.page, blkId: blk.id,
            sx: pos.x, sy: pos.y, cx0: blk.cx || 0, cy0: blk.cy || 0,
            before: this._snap(pos.page), moved: false };
          return true;
        }
      }
      this.blockDrag = { mode: 'move', id: e.pointerId, page: pos.page, blkId: blk.id,
        dx: pos.x - blk.x, dy: pos.y - blk.y, before: this._snap(pos.page), moved: false };
      return true;
    }
    this._setBlockSel(null);
    return false;
  }

  /* 套索落点分派：右下角手柄 → 缩放；选区内部 → 移动；其余 → 新画套索 */
  _drawCapture() {
    const cap = this.capture; if (!cap) return;
    const svg = this.svgEls[cap.page]; if (!svg) return;
    let t = svg.querySelector('.capture-path');
    if (!t) {
      t = document.createElementNS('http://www.w3.org/2000/svg', 'path');
      t.setAttribute('class', 'capture-path');
      svg.appendChild(t);
    }
    t.setAttribute('d', lassoPathD(cap.pts));
  }
  pageToClient(page, x, y) {
    const wr = this.wrap.getBoundingClientRect();
    return { x: wr.left + this.tx + (x + this._pageLeft(page)) * this.scale,
             y: wr.top + this.ty + (y + this.pageTops[page]) * this.scale };
  }
  _lassoDown(pos, pointerId) {
    if (this.selection && this.selection.page === pos.page) {
      const b = this._selBBox();
      if (b) {
        const handleHit = (this._selHandleR || 10) + 12 / this.scale;
        if (dist(pos.x, pos.y, b.x1, b.y1) <= handleHit) {
          const orig = new Map();
          for (const st of this.pages[pos.page].strokes) {
            if (this.selection.ids.has(st.id)) {
              orig.set(st.id, { nd: st.nd, pts: st.pts.map(p => [p[0], p[1], p[2]]), width: st.width, gx: st.gx ? { pts: st.gx.pts.map(p => [p[0], p[1]]), radii: st.gx.radii.slice(), single: st.gx.single } : null });
            }
          }
          this.lasso = { mode: 'scale', id: pointerId, page: pos.page,
                         ax: b.x0, ay: b.y0, d0: Math.max(dist(pos.x, pos.y, b.x0, b.y0), 1),
                         k: 1, orig, before: this._selectedRows(pos.page) };
          return;
        }
        if (pos.x >= b.x0 && pos.x <= b.x1 && pos.y >= b.y0 && pos.y <= b.y1) {
          const lsx = this._pageLeft(pos.page) + pos.x, lsy = this.pageTops[pos.page] + pos.y;
          this.lasso = { mode: 'move', id: pointerId, page: pos.page, lsx, lsy,
                         rawX: b.x0, rawY: b.y0, bw: b.x1 - b.x0, bh: b.y1 - b.y0,
                         curX: b.x0, curY: b.y0, moved: false,
                         befores: { [pos.page]: this._selectedRows(pos.page) } };
          return;
        }
      }
    }
    this._clearSelection();
    this.lasso = { mode: 'draw', id: pointerId, page: pos.page, pts: [[pos.x, pos.y]] };
  }

  _migrateLassoDrag(l, to) {
    const from = l.page;
    if (from === to || !this.selection || !this.pages[from] || !this.pages[to]) return;
    if (!l.befores) l.befores = { [from]: this._selectedRows(from) };
    if (!(to in l.befores)) l.befores[to] = this._selectedRows(to);
    const ox = this._pageLeft(from) - this._pageLeft(to);
    const oy = this.pageTops[from] - this.pageTops[to];
    const moved = [], kept = [];
    for (const st of this.pages[from].strokes) {
      if (this.selection.ids.has(st.id)) {
        st.pts = st.pts.map(p => [p[0] + ox, p[1] + oy, p[2]]);
        if (st.rect) st.rect = [st.rect[0] + ox, st.rect[1] + oy, st.rect[2], st.rect[3]];
        if (st.gx) st.gx = { pts: st.gx.pts.map(p => [p[0] + ox, p[1] + oy]), radii: st.gx.radii, single: st.gx.single };
        if (st.nd) st.nd = shiftNdPath(st.nd, ox, oy);
        delete st._bb; delete st._svg;
        moved.push(st);
      } else kept.push(st);
    }
    if (!moved.length) return;
    this.pages[from].strokes = kept;
    this.pages[to].strokes = (this.pages[to].strokes || []).concat(moved);
    l.page = to;
    this.selection.page = to;
    if (l.rawX != null) { l.rawX += ox; l.rawY += oy; l.curX += ox; l.curY += oy; }
    l.moved = true;
    this.renderPage(from);
    this.renderPage(to);
  }

  _lassoMove(e) {
    const l = this.lasso; if (!l) return;
    if (l.mode === 'move') {
      const wp = this._wrapPos(e);
      const wr = this.wrap.getBoundingClientRect();
      const edge = 64;
      if (this.pages.length > 1) {
        if (wp.y > wr.height - edge) {
          this.ty -= Math.min(22, (wp.y - (wr.height - edge)) * 0.45);
          this._clampPan(); this.applyTransform();
        } else if (wp.y < edge) {
          this.ty += Math.min(22, (edge - wp.y) * 0.45);
          this._clampPan(); this.applyTransform();
        }
      }
      const sx = (wp.x - this.tx) / this.scale, sy = (wp.y - this.ty) / this.scale;
      const rdx = sx - l.lsx, rdy = sy - l.lsy;
      if (rdx || rdy) {
        l.lsx = sx; l.lsy = sy;
        l.rawX += rdx; l.rawY += rdy;
        const sn = this._snapLeftBottom(l.page, l.rawX, l.rawY, l.bw, l.bh);
        const dx = sn.x - l.curX, dy = sn.y - l.curY;
        l.curX = sn.x; l.curY = sn.y;
        if (dx || dy) {
          l.moved = true;
          for (const st of this.pages[l.page].strokes) {
            if (this.selection && this.selection.ids.has(st.id)) {
              st.pts = st.pts.map(p => [p[0] + dx, p[1] + dy, p[2]]);
              if (st.rect) st.rect = [st.rect[0] + dx, st.rect[1] + dy, st.rect[2], st.rect[3]];
              if (st.gx) st.gx = { pts: st.gx.pts.map(p => [p[0] + dx, p[1] + dy]), radii: st.gx.radii, single: st.gx.single };
              if (st.nd) st.nd = shiftNdPath(st.nd, dx, dy);
              delete st._bb; delete st._svg;
            }
          }
        }
        // 跨页判定：按选区垂直中心（退化时按指针）归属目标页，跨页时整组迁移
        const b = this._selBBox();
        const refY = b ? this.pageTops[l.page] + (b.y0 + b.y1) * 0.5 : sy;
        let target = l.page;
        for (let i = 0; i < this.pages.length; i++) {
          const top = this.pageTops[i], bot = top + this.pageSizes[i].h;
          if (refY >= top && refY <= bot) { target = i; break; }
        }
        if (target === l.page && this.pages.length > 1) {
          let bestD = 1e18;
          for (let i = 0; i < this.pages.length; i++) {
            const top = this.pageTops[i], bot = top + this.pageSizes[i].h;
            const d = refY < top ? top - refY : (refY > bot ? refY - bot : 0);
            if (d < bestD) { bestD = d; target = i; }
          }
        }
        if (target !== l.page) this._migrateLassoDrag(l, target);
        else this.renderPage(l.page);
        this._drawSnapGuides(l.page, sn.sx, sn.sy);
      }
      return;
    }
    const pos = this._pagePos(e); if (!pos) return;
    if (l.mode === 'draw') {
      if (pos.page !== l.page) return;
      // 落笔起点附近采样极密且方向噪声大，不过滤会在平滑后拧出小疙瘩
      const lp = l.pts[l.pts.length - 1];
      if (lp && dist(pos.x, pos.y, lp[0], lp[1]) < 2) return;
      l.pts.push([pos.x, pos.y]);
      const svg = this.svgEls[l.page];
      let t = svg.querySelector('.lasso-path');
      if (!t) {
        t = document.createElementNS('http://www.w3.org/2000/svg', 'path');
        t.setAttribute('class', 'lasso-path');
        svg.appendChild(t);
      }
      t.setAttribute('d', lassoPathD(l.pts));
    } else if (l.mode === 'scale') {
      if (pos.page !== l.page) return;
      // 以选框左上角为锚点等比缩放：位置与笔宽同缩；每帧从原始快照重算，不累计误差
      const k = clamp(dist(pos.x, pos.y, l.ax, l.ay) / l.d0, 0.1, 10);
      l.k = k;
      for (const st of this.pages[l.page].strokes) {
        const o = l.orig.get(st.id); if (!o) continue;
        st.pts = o.pts.map(p => [l.ax + (p[0] - l.ax) * k, l.ay + (p[1] - l.ay) * k, p[2]]);
        st.width = o.width * k;
        if (o.gx) st.gx = { pts: o.gx.pts.map(p => [l.ax + (p[0] - l.ax) * k, l.ay + (p[1] - l.ay) * k]), radii: o.gx.radii.map(r2 => r2 * k), single: o.gx.single };
        if (o.nd) st.nd=o.nd.replace(/([ML])\s*(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)/g,
          (_,cmd,x,y)=>cmd+(l.ax+(+x-l.ax)*k).toFixed(4)+' '+(l.ay+(+y-l.ay)*k).toFixed(4));
        delete st._bb; delete st._svg;
      }
      this.renderPage(l.page);
    }
  }
  _selBBox() {
    if (!this.selection) return null;
    let x0 = 1e18, y0 = 1e18, x1 = -1e18, y1 = -1e18, any = false;
    for (const st of this.pages[this.selection.page].strokes) {
      if (!this.selection.ids.has(st.id)) continue;
      any = true;
      for (const p of st.pts) { x0 = Math.min(x0, p[0]); y0 = Math.min(y0, p[1]); x1 = Math.max(x1, p[0]); y1 = Math.max(y1, p[1]); }
    }
    return any ? { x0: x0 - 10, y0: y0 - 10, x1: x1 + 10, y1: y1 + 10 } : null;
  }
  _drawSelBox() {
    const svg = this.svgEls[this.selection.page];
    for (const cls of ['.sel-box', '.sel-handle']) {
      const old = svg.querySelector(cls); if (old) old.remove();
    }
    const b = this._selBBox(); if (!b) return;
    const r = document.createElementNS('http://www.w3.org/2000/svg', 'rect');
    r.setAttribute('class', 'sel-box');
    r.setAttribute('x', b.x0); r.setAttribute('y', b.y0);
    r.setAttribute('width', b.x1 - b.x0); r.setAttribute('height', b.y1 - b.y0);
    svg.appendChild(r);
    // 右下角缩放手柄：半径按屏幕像素恒定（页单位随缩放反比）
    const hr = clamp(11 / this.scale, 4, 30);
    this._selHandleR = hr;
    const h = document.createElementNS('http://www.w3.org/2000/svg', 'circle');
    h.setAttribute('class', 'sel-handle');
    h.setAttribute('cx', b.x1); h.setAttribute('cy', b.y1); h.setAttribute('r', hr);
    svg.appendChild(h);
  }
  _clearSelection() {
    if (!this.selection) return;
    const svg = this.svgEls[this.selection.page];
    if (svg) for (const cls of ['.sel-box', '.sel-handle']) {
      const old = svg.querySelector(cls); if (old) old.remove();
    }
    this.selection = null;
    this.lastLassoRegion = null;
    if (this.cb.onLassoRegion) this.cb.onLassoRegion(null);
    if (this.cb.onSelection) this.cb.onSelection(false);
  }
  lassoDelete() {
    if (!this.selection) return;
    const i = this.selection.page;
    const before = this._selectedRows(i);
    this.pages[i].strokes = this.pages[i].strokes.filter(st => !this.selection.ids.has(st.id));
    this.selection = null;
    this.renderPage(i);
    this._commit(i, before, "[]", true);
    if (this.cb.onSelection) this.cb.onSelection(false);
  }
  lassoCopy() {
    if (!this.selection) return;
    const i = this.selection.page, page = this.pages[i];
    const copies = [], newIds = new Set();
    for (const st of page.strokes) {
      if (!this.selection.ids.has(st.id)) continue;
      const c = { ...st, id: strokeId(), pts: st.pts.map(p => [p[0] + 18, p[1] + 18, p[2]]) };
      if (c.gx) c.gx = { pts: c.gx.pts.map(p => [p[0] + 18, p[1] + 18]), radii: c.gx.radii.slice(), single: c.gx.single };
      if (c.nd) c.nd=shiftNdPath(c.nd,18,18);
      delete c._bb; delete c._svg;
      copies.push(c); newIds.add(c.id);
    }
    if (!copies.length) return;
    page.strokes = page.strokes.concat(copies);
    this.selection = { page: i, ids: newIds }; // 选中副本，可直接拖走
    this.renderPage(i);
    this._added(i, copies);
    if (this.cb.onSelection) this.cb.onSelection(true);
  }
  /* 选区改色（v0.92.0）：把选中的笔迹整批换色，走历史快照可撤销 */
  lassoRecolor(color) {
    if (!this.selection) return;
    const i = this.selection.page;
    const before = this._selectedRows(i);
    let n = 0;
    for (const st of this.pages[i].strokes) {
      if (!this.selection.ids.has(st.id)) continue;
      st.color = color; delete st._svg; n++;
    }
    if (!n) return;
    this.renderPage(i);
    this._commit(i, before, this._selectedRows(i), true);
  }
  lassoClear() { this._clearSelection(); }

  _finishLasso() {
    const l = this.lasso; this.lasso = null;
    const svg = this.svgEls[l.page];
    const t = svg.querySelector('.lasso-path'); if (t) t.remove();
    if (l.mode === 'scale') {
      if (l.k && l.k !== 1) this._commit(l.page, l.before, this._selectedRows(l.page), true);
      this.renderPage(l.page);
      return;
    }
    if (l.mode === 'move') {
      this._clearSnapGuides();
      if (l.moved) {
        this.selection = { page: l.page, ids: this.selection ? this.selection.ids : new Set() };
        const befores = l.befores || { [l.page]: l.before };
        for (const pk of Object.keys(befores)) {
          const pi = +pk;
          this.renderPage(pi);
          this._commit(pi, befores[pi], this._selectedRows(pi), true);
        }
      }
      return;
    }
    // draw → 选中
    const pts = l.pts;
    if (pts.length < 3) return;
    const { closed, polyPts } = lassoClosure(pts);
    const ids = new Set();
    let px0 = 1e18, py0 = 1e18, px1 = -1e18, py1 = -1e18;
    for (const q of polyPts) {
      if (q[0] < px0) px0 = q[0]; if (q[1] < py0) py0 = q[1];
      if (q[0] > px1) px1 = q[0]; if (q[1] > py1) py1 = q[1];
    }
    const inPoly = (x, y) => {
      let inside = false;
      for (let i = 0, j = polyPts.length - 1; i < polyPts.length; j = i++) {
        const [xi, yi] = polyPts[i], [xj, yj] = polyPts[j];
        if ((yi > y) !== (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside;
      }
      return inside;
    };
    const nearPoly = (x, y, tol) => {
      for (let i = 0, j = polyPts.length - 1; i < polyPts.length; j = i++) {
        if (distToSeg(x, y, polyPts[j][0], polyPts[j][1], polyPts[i][0], polyPts[i][1]) <= tol) return true;
      }
      return false;
    };
    // 选中规则（v1.8.169 优化）：
    // 闭合圈 → 40% 以上采样点在圈内，或笔迹质心在圈内，或极短笔迹/圆点有任意点在圈内或紧贴圈边（不漏笔画、不误抓外围大框）；
    // 未闭合（划选）→ 轨迹穿过笔迹（短点带 6px 容差）。
    const _lPage = this.pages[l.page];
    const _lActive = pageActiveLayer(_lPage);
    const _lDefInk = pageDefaultInkId(_lPage);
    const _lTarget = _lActive ? _lActive.id : _lDefInk;
    for (const st of _lPage.strokes) {
      if ((st.layerId || _lDefInk) !== _lTarget) continue;
      const spts = st.pts;
      if (!spts || !spts.length) continue;
      let hit = false;
      if (closed) {
        let sx0 = 1e18, sy0 = 1e18, sx1 = -1e18, sy1 = -1e18, cx = 0, cy = 0;
        for (const p of spts) {
          if (p[0] < sx0) sx0 = p[0]; if (p[1] < sy0) sy0 = p[1];
          if (p[0] > sx1) sx1 = p[0]; if (p[1] > sy1) sy1 = p[1];
          cx += p[0]; cy += p[1];
        }
        if (sx1 < px0 - 8 || sx0 > px1 + 8 || sy1 < py0 - 8 || sy0 > py1 + 8) continue;
        cx /= spts.length; cy /= spts.length;
        let inCnt = 0;
        for (const p of spts) if (inPoly(p[0], p[1])) inCnt++;
        if (inCnt / spts.length >= 0.4 || inPoly(cx, cy)) {
          hit = true;
        } else if (spts.length <= 3) {
          hit = inCnt > 0 || nearPoly(cx, cy, Math.max(st.width || 4, 8));
        }
      } else {
        outer: for (let i = 1; i < spts.length; i++) {
          for (let j = 1; j < pts.length; j++) {
            if (segInt(spts[i - 1], spts[i], pts[j - 1], pts[j])) { hit = true; break outer; }
          }
        }
        if (!hit && spts.length <= 2) {
          const tol = Math.max(st.width || 4, 7);
          const mx = spts.length === 2 ? (spts[0][0] + spts[1][0]) * 0.5 : spts[0][0];
          const my = spts.length === 2 ? (spts[0][1] + spts[1][1]) * 0.5 : spts[0][1];
          for (let j = 1; j < pts.length; j++) {
            if (distToSeg(mx, my, pts[j - 1][0], pts[j - 1][1], pts[j][0], pts[j][1]) <= tol) { hit = true; break; }
          }
        }
      }
      if (hit) ids.add(st.id);
    }
    this.lastLassoRegion = { page: l.page, pts: polyPts.map(q => [q[0], q[1]]), rawPts: pts.map(q => [q[0], q[1]]), closed };
    if (this.cb.onLassoRegion) this.cb.onLassoRegion(this.lastLassoRegion);
    if (ids.size) {
      this.selection = { page: l.page, ids };
      this.renderPage(l.page);
      if (this.cb.onSelection) this.cb.onSelection(true);
    }
  }

  /* 笔/鼠双击块判定：两次快速轻点同一块 → 选中它（双击显壳），
     并把两次轻点点出的小圆点撤掉（连同它们的历史条目一起） */
  /* 复选框块点按切换（v0.94.0）：轻点落在 check 块上 → 撤掉这笔点渍并切换对勾状态（走历史可撤销） */
  _checkTap(ink, strokeObj) {
    const pts = strokeObj.pts || [];
    if (!pts.length) return false;
    const dur = performance.now() - (ink.t0 || 0);
    let mnx = 1e9, mxx = -1e9, mny = 1e9, mxy = -1e9, cx = 0, cy = 0;
    pts.forEach(p => { mnx = Math.min(mnx, p[0]); mxx = Math.max(mxx, p[0]); mny = Math.min(mny, p[1]); mxy = Math.max(mxy, p[1]); cx += p[0]; cy += p[1]; });
    cx /= pts.length; cy /= pts.length;
    const bw = mxx - mnx, bh = mxy - mny;
    const small = dur <= 450 && bw <= 14 && bh <= 14;
    const page = this.pages[ink.page];
    const hit = (small && page) ? (page.blocks || []).find(b => (b.type === 'check' || b.type === 'star') && cx >= b.x - 2 && cx <= b.x + b.w + 2 && cy >= b.y - 2 && cy <= b.y + b.h + 2) : null;
    try { window.__checkTaps = 'dur' + Math.round(dur) + 'ms box' + bw.toFixed(0) + 'x' + bh.toFixed(0) + ' pts' + pts.length + ' -> ' + (hit ? 'HIT turn ' + (hit.on ? 'off' : 'on') : (small ? 'miss' : 'not-a-tap')); } catch (e) {}
    if (!hit) return false;
    page.strokes = page.strokes.filter(s2 => s2.id !== strokeObj.id);
    const top = this.history[this.history.length - 1];
    if (top && top.page === ink.page) { this.history.pop(); this._histBytes = Math.max(0, (this._histBytes || 0) - this._entryBytes(top)); }
    this._emitHistory();
    this.mutateBlock(ink.page, hit.id, b => { b.on = !b.on; }, true);
    this.renderPage(ink.page);
    this._save(ink.page);
    return true;
  }
  _tapCheck(ink, strokeObj) {
    if (ink.pts.length > 3 || performance.now() - (ink.t0 || 0) > 350) { this._lastTap = null; return; }
    const page = this.pages[ink.page];
    const hit = this._blockAt(ink.page, strokeObj.pts[0][0], strokeObj.pts[0][1]);
    const now = performance.now();
    if (hit && this._lastTap && now - this._lastTap.t < 450 && this._lastTap.page === ink.page && this._lastTap.blockId === hit.id) {
      page.strokes = page.strokes.filter(s => s.id !== strokeObj.id && s.id !== this._lastTap.strokeId);
      for (let n = 0; n < 2; n++) {
        const top = this.history[this.history.length - 1];
        if (top && top.page === ink.page) { this.history.pop(); this._histBytes = Math.max(0, (this._histBytes || 0) - this._entryBytes(top)); } else break;
      }
      this._lastTap = null;
      this._emitHistory(); this.renderPage(ink.page); this._save(ink.page);
      this._setBlockSel({ page: ink.page, id: hit.id });
      return;
    }
    this._lastTap = { t: now, page: ink.page, blockId: hit ? hit.id : null, strokeId: strokeObj.id };
  }
  /* 手指双击块判定（手指轻点不落墨，只做选择/取消选择） */
  _touchTap(e) {
    const pos = this._pagePos(e); if (!pos) return;
    const hit = this._blockAt(pos.page, pos.x, pos.y);
    const now = performance.now();
    if (hit && this._lastTap && now - this._lastTap.t < 450 && this._lastTap.page === pos.page && this._lastTap.blockId === hit.id) {
      this._lastTap = null;
      this._setBlockSel({ page: pos.page, id: hit.id });
      return;
    }
    this._lastTap = { t: now, page: pos.page, blockId: hit ? hit.id : null, strokeId: null };
    if (!hit && this.blockSel) this._setBlockSel(null);
  }

  _releaseTouch(id) {
    this.touches.delete(id);
    this.swallowed.delete(id);
    this.guarded.delete(id);
    if (this.touches.size === 0) { this.swallowed.clear(); this.guarded.clear(); }
  }

  _up(e, cancelled) {
    const id = e.pointerId;
    if (this.shapeDrag && this.shapeDrag.id === id) { this._shapeUp(cancelled); this._releaseTouch(id); return; }
    if (this.capture && this.capture.id === id) {
      const cap = this.capture; this.capture = null; this.captureArm = false;
      const svg = this.svgEls[cap.page];
      if (svg) { const t = svg.querySelector('.capture-path'); if (t) t.remove(); }
      if (cap.pts.length >= 3 && this.onCircle) this.onCircle(cap.page, cap.pts);
      this._releaseTouch(id);
      return;
    }
    if (e.pointerType === 'pen') this._penTouch();
    // 块拖动收尾
    if (this.blockDrag && this.blockDrag.id === id) {
      const d = this.blockDrag; this.blockDrag = null;
      this._clearSnapGuides();
      if (d.moved) {
        if (d.befores) { for (const p of Object.keys(d.befores)) this._commit(+p, d.befores[p], this._snap(+p)); }
        else this._commit(d.page, d.before, this._snap(d.page));
      }
      else this.renderBlocks(d.page);
      this._releaseTouch(id);
      return;
    }
    // 笔/鼠落墨收尾：cancel 对画笔是提交（橡皮除外）
    if (this.ink && this.ink.id === id) {
      const ink = this.ink; this.ink = null;
      this.lastStrokeEnd = performance.now();
      if (ink.tool === 'hlFill') {
        if (ink.changed && ink.dirtyPages) {
          for (const j of ink.dirtyPages) this._added(j, this.pages[j].strokes.slice(ink.befores.get(j)));
        }
        this._releaseTouch(id);
        return;
      }
      const _st0 = performance.now();
      // 橡皮攒着没处理的轨迹段先同步处理完，再结算提交
      if (this._eraseRaf) { cancelAnimationFrame(this._eraseRaf); this._eraseRaf = null; }
      if (ink.tool === 'eraserPartial' || ink.tool === 'eraserStroke') this._flushErase(ink);
      const svg = this.svgEls[ink.page];
      const temp = svg ? svg.querySelector('.temp-stroke') : null;
      const cursor = svg ? svg.querySelector('.eraser-cursor') : null; if (cursor) cursor.remove();
      if (ink.tool === 'pen' || ink.tool === 'highlighter') {
        try { const L = (window.__settlePre = window.__settlePre || []); L.push({ tool: ink.tool, page: ink.page, dataBefore: (this.pages[ink.page].strokes || []).length, tempFound: !!temp, tempKids: temp ? temp.childElementCount : -1, nTemp: svg ? svg.querySelectorAll('.temp-stroke').length : -1, nCom: svg ? svg.querySelectorAll('.committed-stroke').length : -1, ovA: !!this._ovA, ovOff: !!this._ovOff, nPts: (ink.pts || []).length, nSpts: (ink.spts || []).length }); if (L.length > 8) L.shift(); } catch (e) {}
        this._liveClear();
        this._ensureStage(ink);
        // 抬笔补入真实落点并按比例淡出（最后一笔不缩水）；落点跳太远或方向
        // 急转弯的多半是笔的异常上报，宁可不要也不能多出一截乱线
        const upPos = this._pagePos(e);
        if (ink.dampTime==null && upPos && upPos.page === ink.page) {
          const lp = ink.pts[ink.pts.length - 1];
          if (!lp) {
            ink.pts.push([upPos.x, upPos.y, 0.3]);
            ink.spts.push([this._pageLeft(ink.page) + upPos.x, this.pageTops[ink.page] + upPos.y, 0.3]);
          } else {
            const d = dist(lp[0], lp[1], upPos.x, upPos.y);
            if (d > 1.5 && d <= 10) {
              let ok = true;
              if (ink.pts.length >= 2) {
                const pp = ink.pts[ink.pts.length - 2];
                const v1 = [lp[0] - pp[0], lp[1] - pp[1]], v2 = [upPos.x - lp[0], upPos.y - lp[1]];
                const l1 = Math.hypot(v1[0], v1[1]) || 1, l2 = Math.hypot(v2[0], v2[1]) || 1;
                ok = (v1[0] * v2[0] + v1[1] * v2[1]) / (l1 * l2) > -0.35;
              }
              if (ok) {
                ink.pts.push([upPos.x, upPos.y, lp[2]]);
                ink.spts.push([this._pageLeft(ink.page) + upPos.x, this.pageTops[ink.page] + upPos.y, lp[2]]);
              }
            }
          }
        }
        try {
        const allSegs = (ink.doneSegs || []).concat([{ page: ink.page, pts: ink.pts }])
          .filter(sg => sg.pts && sg.pts.length >= 1);
        if ((!cancelled || ink.spts.length > 1) && allSegs.length) {
          if (allSegs.length === 1 && allSegs[0].page === ink.startPage) {
            // 单页笔迹：与旧版完全一致的同帧结算
            const _ls = ensurePageLayers(this.pages[ink.page]);
            let _actL = pageActiveLayer(this.pages[ink.page]);
            if (!_actL || _actL.kind === 'base') _actL = _ls.find(l => l.id === pageDefaultInkId(this.pages[ink.page])) || _ls[_ls.length - 1];
            let _unhid = false;
            if (_actL && _actL.visible === false) { _actL.visible = true; _unhid = true; }
            const strokeObj = { id: 's' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6),
                                tool: ink.tool, color: ink.tool === 'pen' ? this._inkColor() : this.color, width: this.size, pts: ink.pts, pf: this._penFeel(), layerId: _actL ? _actL.id : pageDefaultInkId(this.pages[ink.page]) };
            bakeGx(strokeObj);
            this.pages[ink.page].strokes.push(strokeObj);
            const _topL = _ls.length ? _ls[_ls.length - 1] : null;
            const _isTop = !!(_topL && _topL.id === strokeObj.layerId && _topL.kind !== 'base' && _topL.visible !== false);
            const _svgOut = strokeSvg(strokeObj);
            try { const L = window.__settlePre; if (L && L.length) { const e0 = L[L.length - 1]; e0.svgLen = _svgOut.length; e0.branch = (temp && _svgOut && _isTop && !_unhid) ? 'temp' : 'render'; } } catch (e) {}
            if (temp && _svgOut && _isTop && !_unhid) {
              // 同帧原地把活笔迹换成成品（不删节点、不整页重绘），画面不断档
              temp.innerHTML = _svgOut;
              temp.setAttribute('class', 'committed-stroke');
            } else {
              if (temp) temp.remove();
              this.renderPage(ink.page);
            }
            if (_unhid && typeof toast === 'function') toast(typeof UI_LANG !== 'undefined' && UI_LANG === 'zh' ? '已自动显示当前页隐藏的笔迹层' : 'Unhid ink layer on this page');
            this._added(ink.page, [strokeObj]);
            if(strokeObj.width<.2||strokeObj.width*this.scale*(window.devicePixelRatio||1)<2)this._scheduleCoverage();
            ink._settled = true;
            if (!this._checkTap(ink, strokeObj)) this._tapCheck(ink, strokeObj);
          } else {
            // 跨页笔迹：逐段落库（续段带 cont），逐页提交历史，逐页重绘结算
            const byPage = new Map();
            allSegs.forEach((sg, k) => {
              const _al = pageActiveLayer(this.pages[sg.page]);
              const obj = { id: 's' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6) + k,
                            tool: ink.tool, color: ink.tool === 'pen' ? this._inkColor() : this.color, width: this.size, pts: sg.pts, cont: k > 0, pf: this._penFeel(), endOk: k === allSegs.length - 1, layerId: _al ? _al.id : pageDefaultInkId(this.pages[sg.page]) };
              bakeGx(obj);
              if (!byPage.has(sg.page)) byPage.set(sg.page, []);
              byPage.get(sg.page).push(obj);
            });
            for (const [j, objs] of byPage) {
              for (const o of objs) this.pages[j].strokes.push(o);
              this._added(j, objs);
              ink._settled = true;
              this.renderPage(j);
            }
            try { const x = window.__xpage || (window.__xpage = { n: 0, segs: 0 }); x.n++; x.segs += allSegs.length; } catch (err) {}
          }
        } else {
          if (temp) temp.remove();
          if ((ink.doneSegs || []).length) { for (const sg of ink.doneSegs) this.renderPage(sg.page); this.renderPage(ink.page); }
        }
        } catch (err) {
          try { window.__settleErr = String(err && err.message || err) + ' | ' + String(err && err.stack || '').split('\n')[1]; } catch (e) {}
          try { this.renderPage(ink.page); } catch (e) {}
          try { if (!ink._settled) this._save(ink.page); } catch (e) {}
        }
        try { const L = window.__settlePre; if (L && L.length) { const e0 = L[L.length - 1]; const svg2 = this.svgEls[ink.page]; e0.dataAfter = (this.pages[ink.page].strokes || []).length; e0.domKids = svg2 ? svg2.childElementCount : -1; e0.nTempA = svg2 ? svg2.querySelectorAll('.temp-stroke').length : -1; } } catch (e) {}
        /* 结算耗时环（v1.8.19）：每笔结算的总耗时+当时倍数+live 路径持久化，
           闪退重启后在诊断头部 Recent settles 读回——定位「写字卡一下」是
           结算卡（快照/提交）还是渲染卡（live 帧） */
        try { const rec = { t: Date.now(), scale: +this.scale.toFixed(2), ms: Math.round(performance.now() - _st0), strokes: (this.pages[ink.page].strokes || []).length, ov: this._ovOff ? 'svg' : 'ov', hb: Math.round((this._histBytes || 0) / 1048576), rb: Math.round((this._redoBytes || 0) / 1048576) }; const arr = JSON.parse(localStorage.getItem('notes.settles') || '[]'); arr.push(rec); while (arr.length > 12) arr.shift(); localStorage.setItem('notes.settles', JSON.stringify(arr)); } catch (e) {}
      } else if (ink.befores) {
        // 橡皮（可跨页）：逐页提交被擦动的页
        for (const [j, bf] of ink.befores) {
          if (ink.dirtyAll && ink.dirtyAll.has(j)) this._finishErase(j, bf);
        }
      }
      this._releaseTouch(id);
      return;
    }
    if (this.lasso && this.lasso.id === id) { this._finishLasso(); this._releaseTouch(id); return; }
    if (this.panCand && this.panCand.id === id) {
      const cand = this.panCand; this.panCand = null;
      const crec = this.touches.get(id);
      this.touches.delete(id);
      if (!cancelled) {
        const wp = this._wrapPos(e);
        const isTap = performance.now() - cand.t0 < 250 && dist(wp.x, wp.y, cand.sx, cand.sy) < 8;
        // 书写时段内的大接触面短触多半是掌弹跳，不当点按（防误选块/误触）
        if (isTap && !(this._inWriteSession() && crec && (crec.w >= 20 || crec.h >= 20))) { this._palmLog('tap', crec); this._touchTap(e); }
        else this._palmLog('up-quiet', crec);
      }
      return;
    }
    if (this.pan && this.pan.id === id) {
      const wasPen = this.pan.byPen;
      const panT0 = this.pan.t0 || 0, panSx = this.pan.sx, panSy = this.pan.sy;
      const panRef = this.pan;
      this.pan = null;
      if (!wasPen) {
        this._clampPan(); this.applyTransform();
        const wp = this._wrapPos(e);
        const isTap = performance.now() - panT0 < 250 && dist(wp.x, wp.y, panSx, panSy) < 8;
        if (isTap) this._touchTap(e);
        else this._startFling(panRef);
      }
      this.touches.delete(id);
      return;
    }
    if (this.graphPinch && (this.graphPinch.idA === id || this.graphPinch.idB === id)) {
      const gp = this.graphPinch; this.graphPinch = null;
      if (gp.moved) this._save(gp.page);
      const otherId = gp.idA === id ? gp.idB : gp.idA;
      this.touches.delete(id);
      this.swallowed.add(otherId);
      return;
    }
    if (this.pinch && (this.pinch.idA === id || this.pinch.idB === id)) {
      // 捏合结束：不回弹（v0.68.0，Wind 要求取消边界回弹）——缩放已在手势中
      // 硬夹，位置由 applyTransform 的 _panRange 硬夹，均无动画。
      const otherId = this.pinch.idA === id ? this.pinch.idB : this.pinch.idA;
      this.pinch = null;
      this.scale = clamp(this.scale, this.minScale, MAX_SCALE);
      this._clampPan(); this.applyTransform();
      this.stage.style.willChange = 'auto';
      // 残留触点记录清掉，避免假捏合
      this.touches.delete(id);
      this.swallowed.add(otherId);
      return;
    }
    this._releaseTouch(id);
  }
  /* 原生低延迟书写层（v1.8.128，方案 2A）抬笔交接：把原生采集的视口 CSS 点列转为
     页坐标、烘焙 gx 并同帧挂入 SVG，待下一帧清掉原生位图，零闪烁、完全兼容撤销/橡皮 */
  nativeStart(x, y) {
    const wr = this.wrap.getBoundingClientRect(), sc = this.scale || 1;
    const left = wr.left + this.tx, top = wr.top + this.ty;
    const pos = this._pageAtStage((x-left)/sc, (y-top)/sc);
    const i = pos?.page, p = this.pages[i];
    const sr = this._inkPageRect(i,wr);
    const tool = this.tool === 'highlighter' ? 'highlighter' : 'pen';
    return { docId: this.doc.id, pageId: p?.id, i, left, top, sc, tool, width: this.size,
      pf: this._penFeel(), color: tool === 'highlighter' ? this.color : this._inkColor(),
      ctm:inkMatrix(this.svgEls[i]),
      layerId: p?.activeLayerId, sr: sr && {left:sr.left,top:sr.top,width:sr.width,height:sr.height} };
  }
  commitNativeStroke(cssPts, cancelled, durMs, seq, outlines, start) {
    if (start && (start.docId !== this.doc?.id || (start.pageId && this.pages[start.i]?.id !== start.pageId))) {
      throw new Error('Native ink target changed before commit');
    }
    if (this._fling) this._cancelFling();
    if (this.reboundAnim) { cancelAnimationFrame(this.reboundAnim); this.reboundAnim = null; }
    const clearNative = () => requestAnimationFrame(() => requestAnimationFrame(() => {
      try {
        if (window.NotesBridge) {
          if (seq != null && NotesBridge.inkClearSeq) NotesBridge.inkClearSeq(seq);
          else if (NotesBridge.inkClear) NotesBridge.inkClear();
        }
      } catch (e) {}
    }));
    if (!cssPts || !cssPts.length || !this.doc || !this.pages.length) { clearNative(); return; }
    const _t0 = performance.now();
    this._penTouch();
    this.lastStrokeEnd = _t0;
    const trace = { seq, utc: Date.now(), kind: this.doc.kind, dur: durMs, pts: cssPts.length, route: 'cross-page' };
    const frame = start || this.nativeStart(cssPts[0][0], cssPts[0][1]);
    trace.startCaptured = !!start;
    trace.previewYpx = frame.previewYpx ?? null;
    trace.scale = frame.sc; trace.tool = frame.tool;
    trace.width = frame.width;
    trace.ctmDown=frame.ctm;
    trace.ctmCommit=inkMatrix(this.svgEls[frame.i]);
    trace.pressureRange=frame.pf.pr;
    trace.native=frame.native;
    trace.inkPlane=this._inkPlane?'viewport':'page';
    if(frame.native?.compareMs){
      // Probe the SVG during overlap and after expected removal, without retaining paths.
      const index=frame.i,pageId=frame.pageId,docId=frame.docId;
      for(const ms of [350,950])setTimeout(()=>{
        if(this.doc?.id!==docId || this.pages[index]?.id!==pageId)return;
        trace['ctm'+ms]=inkMatrix(this.svgEls[index]);
        trace['sample'+ms]=Math.round(performance.now()-_t0);
      },ms);
    }
    const pressure=cssPts.map(p=>p[2]).filter(Number.isFinite).sort((a,b)=>a-b);
    if(pressure.length)trace.p10_50_90=[.1,.5,.9].map(q=>+pressure[Math.floor(q*pressure.length)].toFixed(3));
    const stagePoint = c => [(c[0]-frame.left)/frame.sc, (c[1]-frame.top)/frame.sc];
    let prevSt = stagePoint(cssPts[0]);
    const firstPos = this._pageAtStage(prevSt[0], prevSt[1]);
    if (!firstPos) { clearNative(); return; }
    const startPage = firstPos.page;
    trace.page = startPage + 1;
    trace.historyMs = 0;
    let curPage = startPage;
    let curPts = [[firstPos.x, firstPos.y, Math.max(cssPts[0][2] || 0, 0.05)]];
    const doneSegs = [];
    let prevPr = curPts[0][2];
    for (let i = 1; i < cssPts.length; i++) {
      const c = cssPts[i];
      const st = stagePoint(c);
      const ps = this.pageSizes[curPage], l = this._pageLeft(curPage), top = this.pageTops[curPage];
      const x = st[0] - l, y = st[1] - top;
      const pos = x >= 0 && x <= ps.w && y >= 0 && y <= ps.h
        ? {page:curPage, x, y} : this._pageAtStage(st[0], st[1]);
      if (!pos) continue;
      const pr = Math.max(c[2] || 0, 0.05);
      let guard = 0;
      while (pos.page !== curPage && guard++ < 8) {
        const stepPg = pos.page > curPage ? 1 : -1;
        const upper = Math.min(curPage, curPage + stepPg);
        const by = (this.pageTops[upper] + this.pageSizes[upper].h + this.pageTops[upper + 1]) / 2;
        const dy = st[1] - prevSt[1];
        const t = dy !== 0 ? clamp((by - prevSt[1]) / dy, 0, 1) : 0;
        const cross = [prevSt[0] + (st[0] - prevSt[0]) * t, by, prevPr + (pr - prevPr) * t];
        curPts.push(this._toPage(curPage, cross[0], cross[1], cross[2]));
        doneSegs.push({ page: curPage, pts: curPts });
        curPage += stepPg;
        curPts = [this._toPage(curPage, cross[0], cross[1], cross[2])];
      }
      curPts.push([pos.x, pos.y, pr]);
      prevSt = st; prevPr = pr;
    }
    const allSegs = doneSegs.concat([{ page: curPage, pts: curPts }]).filter(sg => sg.pts && sg.pts.length >= 1);
    if (!allSegs.length) { clearNative(); return; }
    const {pf, tool:curTool, color, width} = frame;
    if (allSegs.length === 1 && allSegs[0].page === startPage) {
      const strokeObj = { id: strokeId(), tool: curTool, color, width, pts: allSegs[0].pts, pf };
      if (outlines && outlines.length) {
        const liveRect = this._inkPageRect(startPage,this._inkPlane && this.wrap.getBoundingClientRect());
        const sr = frame.i === startPage ? frame.sr : null;
        if (sr && liveRect) {
          trace.viewDx = +(liveRect.left - sr.left).toFixed(3);
          trace.viewDy = +(liveRect.top - sr.top).toFixed(3);
        }
        const ps = this.pageSizes[startPage];
        const pgLeft = this._pageLeft(startPage), pgTop = this.pageTops[startPage], sc = frame.sc;
        const useSr = !!(sr && sr.width > 0 && sr.height > 0 && ps && ps.w > 0 && ps.h > 0);
        const rx = useSr ? (ps.w / sr.width) : (1 / sc);
        const ry = useSr ? (ps.h / sr.height) : (1 / sc);
        const m=frame.i===startPage?frame.ctm:null;
        const det=m && m[0]*m[3]-m[1]*m[2];
        const inv=m && m.every(Number.isFinite) && Math.abs(det)>1e-9;
        trace.mapping=inv?'inverse':useSr?'rect':'stage';
        const out=trace.ctmCommit, dpr=window.devicePixelRatio||1;
        const fresh=[0,0,0,0], old=[0,0,0,0];
        let count=0;
        function measure(sum,x,y,u,v){
          const dx=(out[0]*x+out[2]*y+out[4]-u)*dpr;
          const dy=(out[1]*x+out[3]*y+out[5]-v)*dpr;
          sum[0]+=dx; sum[1]+=dy;
          sum[2]=Math.max(sum[2],Math.abs(dx)); sum[3]=Math.max(sum[3],Math.abs(dy));
        }
        const parts = [];
        for (let ri = 0; ri < outlines.length; ri++) {
          const ring = outlines[ri];
          if (!ring || ring.length < 6) continue;
          let d = '';
          for (let vi = 0; vi < ring.length; vi += 2) {
            const px = useSr ? (ring[vi] - sr.left) * rx : (((ring[vi] - frame.left) / sc) - pgLeft);
            const py = useSr ? (ring[vi + 1] - sr.top) * ry : (((ring[vi + 1] - frame.top) / sc) - pgTop);
            const u=ring[vi],v=ring[vi+1];
            const x=inv?(m[3]*(u-m[4])-m[2]*(v-m[5]))/det:px;
            const y=inv?(m[0]*(v-m[5])-m[1]*(u-m[4]))/det:py;
            const sx=x.toFixed(3),sy=y.toFixed(3);
            d += (vi ? 'L' : 'M') + sx + ' ' + sy;
            if(out && frame.i===startPage){
              measure(fresh,+sx,+sy,u,v);
              measure(old,+px.toFixed(3),+py.toFixed(3),u,v);
              count++;
            }
          }
          parts.push(d + 'Z');
        }
        if (parts.length) strokeObj.nd = parts.join(' ');
        if(count){
          const stats=a=>a.map((n,i)=>+(i<2?n/count:n).toFixed(4));
          trace.vertices=count;
          trace.roundPx=stats(fresh);
          trace.oldPx=stats(old);
        }
        try {
          const calcL = frame.left + pgLeft * sc, calcT = frame.top + pgTop * sc;
          if (useSr) { trace.dL = +(sr.left-calcL).toFixed(3); trace.dT = +(sr.top-calcT).toFixed(3); }
          window.__nkDiag = 'nd=' + (strokeObj.nd ? strokeObj.nd.length : 0) + ' rings=' + parts.length
            + ' dpr=' + (window.devicePixelRatio || 1) + ' sc=' + sc.toFixed(3) + ' rxy=' + (1 / rx).toFixed(3) + '/' + (1 / ry).toFixed(3) + ' sh=' + (pf.sh || 0)
            + (useSr ? (' dL=' + (sr.left - calcL).toFixed(2) + ' dT=' + (sr.top - calcT).toFixed(2)) : ' noSr');
        } catch (e) {}
      }
      const _nLs = ensurePageLayers(this.pages[startPage]);
      let _nAct = pageActiveLayer(this.pages[startPage]);
      if (!_nAct || _nAct.kind === 'base') _nAct = _nLs.find(l => l.id === pageDefaultInkId(this.pages[startPage])) || _nLs[_nLs.length - 1];
      trace.route = strokeObj.nd ? 'outline' : 'fallback';
      const _pickId = frame.i === startPage && frame.layerId && _nLs.some(l => l.id === frame.layerId && l.kind !== 'base')
        ? frame.layerId : (_nAct ? _nAct.id : pageDefaultInkId(this.pages[startPage]));
      const _pickL = _nLs.find(l => l.id === _pickId);
      let _nUnhid = false;
      if (_pickL && _pickL.visible === false) { _pickL.visible = true; _nUnhid = true; }
      strokeObj.layerId = _pickId;
      bakeGx(strokeObj);
      this.pages[startPage].strokes.push(strokeObj);
      const svg = this.svgEls[startPage];
      const _nTop = _nLs.length ? _nLs[_nLs.length - 1] : null;
      const _nIsTop = !!(_nTop && _nTop.id === strokeObj.layerId && _nTop.kind !== 'base' && _nTop.visible !== false);
      if (svg && !this._suspended.has(startPage) && _nIsTop && !_nUnhid) {
        if (curTool === 'highlighter') {
          const u = strokeSvgHlUnder(strokeObj), o = strokeSvgHlOver(strokeObj);
          if (u) {
            const gu = document.createElementNS('http://www.w3.org/2000/svg', 'g');
            gu.setAttribute('class', 'committed-stroke');
            gu.innerHTML = u;
            svg.insertBefore(gu, svg.firstChild);
          }
          if (o) {
            const go = document.createElementNS('http://www.w3.org/2000/svg', 'g');
            go.setAttribute('class', 'committed-stroke');
            go.innerHTML = o;
            svg.appendChild(go);
          }
        } else {
          const _svgOut = strokeSvg(strokeObj);
          if (_svgOut) {
            const g = document.createElementNS('http://www.w3.org/2000/svg', 'g');
            g.setAttribute('class', 'committed-stroke');
            g.innerHTML = _svgOut;
            svg.appendChild(g);
          } else this.renderPage(startPage);
        }
      } else {
        this.renderPage(startPage);
      }
      if (_nUnhid && typeof toast === 'function') toast(typeof UI_LANG !== 'undefined' && UI_LANG === 'zh' ? '已自动显示当前页隐藏的笔迹层' : 'Unhid ink layer on this page');
      const tSnap = performance.now();
      this._added(startPage, [strokeObj]);
      if(width<.2||width*this.scale*(window.devicePixelRatio||1)<2)this._scheduleCoverage();
      trace.historyMs = +(performance.now() - tSnap).toFixed(2);
      const fakeInk = { page: startPage, pts: strokeObj.pts, t0: performance.now() - (durMs || 0) };
      if (!this._checkTap(fakeInk, strokeObj)) this._tapCheck(fakeInk, strokeObj);
    } else {
      const byPage = new Map();
      allSegs.forEach((sg, k) => {
        const _al = pageActiveLayer(this.pages[sg.page]);
        const obj = { id: strokeId() + k, tool: curTool, color, width, pts: sg.pts, cont: k > 0, pf, endOk: k === allSegs.length - 1, layerId: _al ? _al.id : pageDefaultInkId(this.pages[sg.page]) };
        bakeGx(obj);
        if (!byPage.has(sg.page)) byPage.set(sg.page, []);
        byPage.get(sg.page).push(obj);
      });
      for (const [j, objs] of byPage) {
        const ts = performance.now();
        for (const o of objs) this.pages[j].strokes.push(o);
        this._added(j, objs);
        trace.historyMs += +(performance.now() - ts).toFixed(2);
        this.renderPage(j);
      }
    }
    try { window.__nativeInkDiag = 'pts ' + cssPts.length + ' · dur ' + (durMs || 0) + 'ms · commit ' + Math.round(performance.now() - _t0) + 'ms'; } catch (e) {}
    trace.commit = Math.round(performance.now() - _t0);
    window.__inkDiag?.record(trace);
    // Two samples per stroke, no continuous polling. A frame callback is not presentation time.
    requestAnimationFrame(() => {
      const at = performance.now();
      trace.toRaf = Math.round(at - _t0);
      if(this.pages[frame.i]?.id===frame.pageId)trace.ctmRaf=inkMatrix(this.svgEls[frame.i]);
      requestAnimationFrame(() => { trace.rafGap = Math.round(performance.now() - at); });
    });
    if (seq != null && window.NotesBridge?.inkFrameReady) {
      try { window.NotesBridge.inkFrameReady(seq); return; } catch (_) {}
    }
    clearNative();
  }
}
