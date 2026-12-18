'use strict';
const assert = require('node:assert/strict'), vm = require('node:vm');
const read = name => require('node:fs').readFileSync(require('node:path').join(__dirname,'../src',name),'utf8');
const src=read('app.js');
function part(a,b){const i=src.indexOf(a),j=src.indexOf(b,i);assert(i>=0&&j>i);return src.slice(i,j)}
const revoked=[],pending={},destroyed=[],calls=[];
const ctx={performance,clearTimeout,state:{},pdfCtx:null,pdfPump:{gen:0},pdfHiTimer:0,PDFJS_OPTS:{},
  URL:{createObjectURL:b=>b,revokeObjectURL:u=>revoked.push(u)},
  Store:{getFile:async id=>({blob:id}),listPageCacheMeta:async()=>[]},
  loadPdfLib:async()=>({getDocument({url}){calls.push(url);return {promise:new Promise(r=>{
    pending[url]=()=>r({destroy:()=>destroyed.push(url)})})}}})};
ctx.window=ctx;
vm.runInNewContext([read('ink-core.js'),read('ink.js'),'this.Engine=InkEngine;',
 part('let pdfOpening = null;', '/* 渲染调度'),part('function pdfTargetW','let pdfHiTimer'),
 part('function pdfWorkingSet','function renderPdfWindow')].join('\n'),ctx);
let y=0,ranges=0;
const pages=Array.from({length:2000},(_,idx)=>({idx,pdfW:600,pdfH:800+idx%11*100}));
const e=ctx.state.engine=Object.assign(Object.create(ctx.Engine.prototype),{
  pages,doc:{kind:'pdf'},pageTops:pages.map(p=>{const top=y;y+=p.pdfH+3;return top}),
  pageSizes:pages.map(p=>({h:p.pdfH})),scale:10,ty:0,curPage:0,
  wrap:{clientHeight:1200,getBoundingClientRect:()=>({height:1200})},
  _winActive:true,_winLo:0,_winHi:-1,_suspended:new Set(pages.keys()),_pageDirty:new Set(),
  svgEls:[],renderPage(i){this._suspended.delete(i)},_noteZoomState(){},cb:{onPdfRange(){ranges++}}
});
for(const top of [-10,0,680,683,803,100000,y-3,220000,8]){
 e.ty=-top*10;e._updatePageWindow();
 for(const [i,p] of pages.entries()){
  assert.equal(!e._suspended.has(i),e.pageTops[i]+p.pdfH>=top-120 && e.pageTops[i]<=top+240);
 }
 for(const f of [0,.5,1]){
  const expected=pages.filter((p,i)=>e.pageTops[i]+f*p.pdfH<top).length;
  assert.equal(e._pageBound(top,f),expected);
 }
}
assert(ranges>=6);
e.ty=-7000;
let plan=ctx.pdfWorkingSet(e,pages,0);
assert(plan.wanted.has(0)&&plan.wanted.has(1)&&!plan.previews.has(1));
e.ty=0;plan=ctx.pdfWorkingSet(e,pages,0);
assert(plan.bytes<=128*1024*1024 && plan.previews.has(1));
(async()=>{
 const tick=()=>new Promise(r=>setImmediate(r));
 const a=ctx.state.doc={kind:'pdf',id:'A'},first=ctx.ensurePdf(a);
 await tick();
 const b=ctx.state.doc={kind:'pdf',id:'B'},second=ctx.ensurePdf(b),duplicate=ctx.ensurePdf(b);
 await tick();pending.B();const current=await second;pending.A();
 assert.equal(await first,null);assert.equal(await duplicate,current);assert.equal(ctx.pdfCtx,current);
 assert.deepEqual(calls,['A','B']);assert.deepEqual(destroyed,['A']);assert.deepEqual(revoked,['A']);
 ctx.state.pages=pages;assert(ctx.currentPdfPage(current,0,pages[0]));
 assert(!ctx.currentPdfPage(current,0,{...pages[0]}));
 const cv={width:4000,height:5000};
 current.nodes=[{querySelector:()=>({querySelectorAll:()=>[cv],replaceChildren(){}})}];
 current.mounted.add(0);current.imgUrls.set(0,'img');ctx.closePdf();
 assert.equal(cv.width,0);assert.deepEqual(revoked,['A','img','B']);
 console.log('large-docs ALL PASS');
})().catch(e=>{console.error(e);process.exitCode=1});
