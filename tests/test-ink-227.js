'use strict';
const assert=require('node:assert/strict'),vm=require('node:vm'),fs=require('node:fs');
const ctx={performance};
ctx.window=ctx;
const src=f=>fs.readFileSync(require('node:path').join(__dirname,'../src',f),'utf8');
vm.runInNewContext(src('ink-core.js')+'\n'+src('ink.js')+'\nthis.Engine=InkEngine;',ctx);
const plane={appendChild(el){el.parentNode=this;}};
const svg={style:{},setAttribute(k,v){this[k]=v;},getAttribute(k){return this[k];}};
const e=Object.assign(Object.create(ctx.Engine.prototype),{
  _inkPlane:plane,_winLo:1,_winHi:1,svgEls:[null,svg],contentW:794,
  pageSizes:[null,{w:750.35,h:1123}],pageTops:[0,1126.12],tx:-3303.87305
});
const near=(x,y)=>assert(Math.abs(x-y)<1e-7);
for(const z of [.35,2,9.52533,10]){
  e.scale=z;e.ty=-e.pageTops[1]*z-100;
  for(const w of [776,1163]){
    const r={width:w,height:760,left:14,top:42};
    e._syncInkPlane(r);
    assert.equal(svg.parentNode,plane);
    const [x,y,a,b]=svg.viewBox.split(' ').map(Number);
    const page=e._inkPageRect(1,r);
    near(w/a,z);near(r.height/b,z);
    near(r.left-x*z,page.left);near(r.top-y*z,page.top);
    assert(svg.style.clipPath.startsWith('inset('));
  }
}
console.log('ALL PASS: viewport ink, fractional page sizes, pan and resize');
