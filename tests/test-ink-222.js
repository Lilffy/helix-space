'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs'),vm=require('node:vm');
const src=f=>fs.readFileSync(require('node:path').join(__dirname,'../src',f),'utf8');
const ctx={ClipperLib:require('../src/clipper.js'),performance};
ctx.window=ctx;
vm.runInNewContext(src('ink-core.js')+'\n'+src('ink.js')+'\nthis.Engine=InkEngine;',ctx);
const st={id:'mock',tool:'pen',color:'#101010',width:6,layerId:'i',
  pts:[[0,50,.1],[100,50,.1]],nd:'M0 49.5L100 49.5L100 50.5L0 50.5Z'};
const p={strokes:[st],layers:[{id:'b',kind:'base'},{id:'i',kind:'ink'}],activeLayerId:'i'};
const e=Object.assign(Object.create(ctx.Engine.prototype),{pages:[p],size:2});
const cut=(x,y,u=x,v=y)=>e._eraseSegment({tool:'eraserPartial'},0,[x,y],[u,v]);
const area=s=>Math.abs(ctx.inkPolygons(s).reduce((a,r)=>a+ctx.ClipperLib.Clipper.Area(r),0))/1e8;
assert(!cut(50,56));
assert.equal(p.strokes[0],st);
assert(cut(50,49,50,51));
assert.equal(p.strokes.length,2);
for(const f of p.strokes) {
  assert(Math.abs(area(f)-49)<.01);
  assert.equal(ctx.strokePathD(JSON.parse(JSON.stringify(f))),f.nd);
}
p.strokes=[{...st,width:10,nd:'M0 45L100 45L100 55L0 55Z'}];
assert(cut(50,50));assert.equal(p.strokes.length,1);
assert(Math.abs(area(p.strokes[0])-(1000-Math.PI))<.03);
assert(!cut(50,50));
assert(cut(20,45));
assert(Math.abs(area(p.strokes[0])-(1000-1.5*Math.PI))<.04);
assert(cut(20,45,80,45));
assert.equal(p.strokes.length,1);
assert(Math.abs(area(p.strokes[0])-(940-1.5*Math.PI))<.05);
e.size=40;assert(cut(-1,50,101,50));assert.equal(p.strokes.length,0);
for (const tool of ['pen','highlighter','fill']){
  p.strokes=[{...st,tool,width:6,nd:null,rect:tool==='fill'?[0,47,100,6]:undefined,
    pf:{v:2,g:1,pr:0,s:0},pts:[[0,50,.1],[50,50,.5],[100,50,.8]]}];
  e.size=2;assert(cut(50,40,50,60));assert.equal(p.strokes.length,2);
}
const nib=.03*96/25.4;
for(const s of [0,.5,3]){
  const pen={...st,nd:null,pf:{v:2,pr:0,s,g:1},width:nib,
    pts:Array.from({length:120},(_,i)=>[i,Math.sin(i/9),i/119])};
  const cache={};
  for(let n=1;n<=120;n++){
    const sub={...pen,pts:pen.pts.slice(0,n)};
    for(const g of [ctx.buildStrokeGeometry(sub),ctx.buildStrokeGeometryInc(sub,cache)])
      assert(g.radii.every(r=>Math.abs(r-nib/2)<1e-8));
  }
}
const group=ctx.fineInkBatch(1,{left:20000});
for(let i=0;i<8;i++)assert(group.add({...st,width:nib,nd:ctx.shiftNdPath(st.nd,0,i)}));
assert.equal(group.drain().match(/M/g).length,8);
for(let i=0;i<8;i++)assert(group.add({...st,width:nib}));
assert.equal(group.drain().match(/M/g).length,1);
assert.equal(ctx.__clipFailures,undefined);
console.log('ALL PASS: outline, near miss, holes, repeated sweeps, split, fill, pressure and coverage');
