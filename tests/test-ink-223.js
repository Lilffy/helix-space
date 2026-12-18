'use strict';
const assert=require('node:assert/strict'),vm=require('node:vm'),fs=require('node:fs');
const ctx={performance};
ctx.window=ctx;
const src=f=>fs.readFileSync(require('node:path').join(__dirname,'../src',f),'utf8');
vm.runInNewContext(src('ink-core.js')+'\n'+src('ink.js')+'\nthis.Engine=InkEngine;',ctx);
function lag(penStab,scale){
  const ink={id:1,tool:'pen',page:0,spts:[[0,0,.5]],pts:[[0,0,.5]]};
  const e=Object.assign(Object.create(ctx.Engine.prototype),{ink,penStab,scale,
    _ensureStage(){},_drawTemp(){},_stageXY:p=>[p.x,0],_pagePos:p=>({x:p.x,y:0,page:0})});
  for(let i=1;i<=100;i++)e._inkMove({pointerId:1,x:i*3/scale,pressure:.5,timeStamp:i*8});
  return 300-ink.pts.at(-1)[0]*scale;
}
for(const scale of [1,2,10]){
  const a=[0,.5,1.5,3].map(v=>lag(v,scale));
  assert(a[0]===0&&a[1]<3&&a[2]>a[1]&&a[3]>40&&a[3]<=48);
  console.log(scale,a.map(v=>v.toFixed(2)));
}
console.log('ALL PASS: damping and zoom');
