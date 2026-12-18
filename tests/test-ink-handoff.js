'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const src = file => fs.readFileSync(require('node:path').join(__dirname, '../src',file),'utf8');
const acks=[], frames=[], samples=[], cleared=[];
const ctx={performance,requestAnimationFrame:f=>frames.push(f),
  NotesBridge:{inkFrameReady:id=>acks.push(id),inkClearSeq:id=>cleared.push(id)},
  __inkDiag:{record:r=>samples.push(r)}, document:{createElementNS:()=>({setAttribute(){}})}};
ctx.window=ctx;
vm.runInNewContext(src('ink-core.js')+'\n'+src('ink.js')+'\nthis.Engine=InkEngine;',ctx);
let left=10, reads=0;
const svg={getBoundingClientRect:()=>({left,top:20,width:200,height:200}),appendChild(){}};
const e=Object.assign(Object.create(ctx.Engine.prototype),{
  doc:{id:'A',kind:'pdf'}, wrap:{getBoundingClientRect(){reads++;return {left,top:20};}},
  pages:['a','b'].map(id=>({id,strokes:[]})),pageSizes:[{w:100,h:100},{w:100,h:100}],
  pageTops:[0,103],contentW:100,svgEls:[svg,svg],_suspended:new Set(),
  scale:2,tx:0,ty:0,tool:'pen',size:3,_inkColor:()=>'#111111',_penFeel:()=>({s:1,g:1}),
  _checkTap:()=>false,_tapCheck(){},_commit(){},renderPage(){}
});
const s=e.nativeStart(30,40);
s.previewYpx=3;
left=40;e.scale=3;e.tool='highlighter';e.size=7;
const pts=[[30,40,.4],[50,60,.6]], rings=[[30,40,50,60,30,60]];
e.commitNativeStroke(pts,false,100,8,rings,s);
const st=e.pages[0].strokes[0];
assert.equal(st.nd,'M10.000 10.000L20.000 20.000L10.000 20.000Z');
assert.equal(st.pts[1][0],20);
assert.equal(st.tool,'pen');
assert.equal(st.width,3);
assert.equal(samples[0].viewDx,30);
assert.equal(samples[0].previewYpx,3);
// Preview-only shift must not enter the recorded center line or the native outline.
assert.equal(st.pts[1][1],20);
assert.equal(reads,1);
assert.deepEqual(acks,[8]);
e.doc.id='B';
assert.throws(()=>e.commitNativeStroke(pts,false,100,9,rings,s),/target changed/);
assert.equal(e.pages[0].strokes.length,1);
e.doc.id='A';e.tool='pen';left=10;e.scale=2;
e.commitNativeStroke([[30,210,.4],[30,240,.4]],false,100,10,[],s);
assert.equal(e.pages[1].strokes.length,1);
assert.equal(samples[1].route,'cross-page');
assert.deepEqual(acks,[8,10]);
delete ctx.NotesBridge.inkFrameReady;
e.commitNativeStroke(pts,false,100,11,[]);
while(frames.length)frames.shift()();
assert.deepEqual(cleared,[11]);
assert.equal(samples[2].route,'fallback');
ctx.devicePixelRatio=2.75;
svg.getScreenCTM=()=>({a:2,b:0,c:0,d:2,e:9,f:21});
const frozen=e.nativeStart(30,40);
e.commitNativeStroke(pts,false,100,12,rings,frozen);
assert.equal(samples[3].mapping,'inverse');
assert.equal(samples[3].vertices,3);
assert.equal(String(samples[3].roundPx),'0,0,0,0');
assert.equal(String(samples[3].oldPx),'-2.75,2.75,2.75,2.75');
assert.equal(e.pages[0].strokes.at(-1).nd,'M10.500 9.500L20.500 19.500L10.500 19.500Z');
svg.getScreenCTM=()=>({a:2,b:0,c:0,d:2,e:10,f:20});
e.commitNativeStroke(pts,false,100,13,rings,frozen);
assert.equal(String(samples[4].roundPx),'2.75,-2.75,2.75,2.75');
svg.getScreenCTM=()=>({a:0,b:0,c:0,d:0,e:0,f:0});
e.commitNativeStroke(pts,false,100,14,rings,e.nativeStart(30,40));
assert.equal(samples[5].mapping,'rect');
console.log('ALL PASS: frozen mapping, brush, target guard, cross-page, frame bridge and fallback');
