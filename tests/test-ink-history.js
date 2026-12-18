'use strict';
const assert = require('node:assert/strict');
const vm = require('node:vm');
const read = name => require('node:fs').readFileSync(require('node:path').join(__dirname,'../src',name),'utf8');
const ctx={ClipperLib:require("../src/clipper.js"),performance,requestAnimationFrame(){}, NotesBridge:{inkFrameReady(){}},
  document:{createElementNS:()=>({setAttribute(){}})}};
ctx.window=ctx;
vm.runInNewContext(read('ink-core.js')+'\n'+read('ink.js')+'\nthis.Engine=InkEngine;',ctx);
const stroke = id => ({id,tool:'pen',color:'#111111',width:2,pts:[[1,2,.4],[3,4,.7]],
  gx:{pts:[[1,2],[3,4]],radii:[.5,.7]},nd:'M1 2L3 4L4 2Z',layerId:'ink'});
const p={id:'A',strokes:[],blocks:[],activeLayerId:'ink',layers:[
  {kind:'base',id:'base'},{kind:'image',id:'photo',src:'data:image/png;base64,'+'x'.repeat(1000000)},
  {kind:'ink',id:'ink'}]};
const rect=()=>({left:0,top:0,width:100,height:100});
const e=Object.assign(Object.create(ctx.Engine.prototype),{
  doc:{id:'D',kind:'notebook'},pages:[p],cb:{},history:[],redoStack:[],size:3,tool:'pen',
  renderPage(){},refreshPaper(){},_save(){},_penFeel:()=>({s:1}),_inkColor:()=>'#111111',
  tx:0,ty:0,scale:1,contentW:100,pageSizes:[{w:100,h:100}],pageTops:[0],
  svgEls:[{getBoundingClientRect:rect,appendChild(){}}],wrap:{getBoundingClientRect:rect},
  _suspended:new Set(),_checkTap:()=>false,_tapCheck(){}
});
const data=()=>JSON.stringify(p.strokes.map(st=>e._cleanStroke(st)));
const roundtrip=(before,after)=>{
  const n=e._histBytes;
  e.undo();assert.equal(data(),before);
  e.redo();assert.equal(data(),after);
  assert.equal(e._histBytes,n);assert.equal(e._redoBytes,0);
};
const add=st=>{p.strokes.push(st);e._added(0,[st]);};
for (const id of ['a','b','c','d']) add(stroke(id));
let before=data();
e.selection={page:0,ids:new Set(['a','c'])};e.lassoRecolor('#445566');
roundtrip(before,data());
before=data();
e.selection={page:0,ids:new Set(['a','c'])};e.lassoDelete();
roundtrip(before,data());
before=data();
const erase=e._eraseBefore(0);
const fragments=[stroke('b'),stroke('b2')];fragments[0].pts[0][0]=.8;
p.strokes.splice(0,1,...fragments);e._finishErase(0,erase);
roundtrip(before,data());
before=data();
const whole=e._eraseBefore(0);
p.strokes=p.strokes.filter(s=>s.id==='b2');
e._finishErase(0,whole);
roundtrip(before,data());
const photo=p.layers[1].src;
p.blocks=[{src:photo}];
const snap=e._snap(0);assert(snap.json.length < 2000);
p.layers.splice(1,1);p.blocks=[];
e._commit(0,snap,e._snap(0));
e.undo();assert.equal(p.layers[1].src,photo);assert.equal(p.blocks[0].src,photo);
e.redo();assert.equal(p.layers.length,2);e.undo();
add(stroke('new'));assert.equal(e.redoStack.length,0);
for (let i=0;i<120;i++) add(stroke('s'+i));
assert.equal(e.history.length,100);
assert.equal(e._histBytes,e.history.reduce((n,h)=>n+e._entryBytes(h),0));
for(let i=0;i<100;i++) e.undo();
assert.equal(e._histBytes,0);
for(let i=0;i<100;i++) e.redo();
assert.equal(e._redoBytes,0);
// Production native path must not ask for an entire snapshot, even with large image data.
p.strokes=Array.from({length:2000},(_,i)=>stroke('dense'+i));
before=data();
const oldSize=JSON.stringify({s:p.strokes,b:p.blocks,l:p.layers,al:p.activeLayerId}).length;
e._snap=()=>{throw Error('full-page snapshot on pen-up');};
e.commitNativeStroke([[1,2,.4],[3,4,.7]],false,100,42,[[1,2,3,4,4,2]]);
const last=e.history.at(-1);
assert(last.delta);assert(!last.after.includes('_svg'));assert(last.after.length<4096);
const after=data();roundtrip(before,after);
console.log('2000 strokes + image layer/block, old pre-edit chars='+oldSize+', new history chars='+(last.before.length+last.after.length));
// Exercise the real eraser, including a partial cut reusing the original stroke ID.
e.history=[];e._histBytes=0;
p.strokes=[{...stroke('line'),nd:'M0 19L100 19L100 21L0 21Z',pts:[[0,20,.5],[50,20,.5],[100,20,.5]],gx:{pts:[[0,20],[50,20],[100,20]],radii:[1,1,1]}}];
const uncut=data(), ink={tool:'eraserPartial',startPage:0,before:e._eraseBefore(0)};
assert(e._eraseOn(ink,0,[50,10],[50,30]));
e._finishErase(0,ink.befores.get(0));
assert.equal(p.strokes.length,2);
roundtrip(uncut,data());
before=data();
e.selection={page:0,ids:new Set([p.strokes[0].id])};
const sel=e._selectedRows(0);
p.strokes[0].pts[0][0]+=5;
e._commit(0,sel,e._selectedRows(0),true);
roundtrip(before,data());
const stack=[{before:{length:20*1024*1024}}, {after:'new'}];
e._histBytes=stack.reduce((n,h)=>n+e._entryBytes(h),0);
e._trimHistory(stack,'_histBytes');
assert.equal(stack.length,1);
assert.equal(e._histBytes,6);
console.log('ALL PASS: native append, erase, fragment order, lasso, images, redo invalidation, history limits');
