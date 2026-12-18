'use strict';
const assert=require('node:assert/strict'),vm=require('node:vm');
const read=f=>require('node:fs').readFileSync(require('node:path').join(__dirname,'../src',f),'utf8');
const src=read('app.js');
assert(!/notes\.skin|tesseract.min.js/.test(read('index.html')));
assert(!read('app.css').includes('html[data-skin="terminus"]'));
const chunk=(a,b)=>{const i=src.indexOf(a),j=src.indexOf(b,i);assert(i>=0&&j>i);return src.slice(i,j)};
const scripts=[],ctx={NotesBridge:{},document:{head:{appendChild:s=>scripts.push(s)},createElement:()=>({remove(){}})},
  pushErr(){},toast(){},setTimeout,clearTimeout};
ctx.window=ctx;
vm.runInNewContext(chunk('function buildRegionCanvas','function distToPolyline')+
  chunk('function tryNativePage','let pdfOpening = null;'),ctx);
(async()=>{
 assert.equal(scripts.length,0);
 const first=ctx.loadOcrWorker();assert.equal(first,ctx.loadOcrWorker());
 scripts[0].onerror();await assert.rejects(first);
 const second=ctx.loadOcrWorker();assert.equal(scripts.length,2);
 let created=0;
 const worker={recognize:async()=>({data:{text:' 中 文 '}})};
 ctx.Tesseract={async createWorker(lang,mode,options){
   assert.equal(lang,'chi_sim+eng');assert.equal(options.gzip,false);
   if(++created===1)throw Error('test failure');
   return worker;
 }};
 scripts[1].onload();await assert.rejects(second);
 const [a,b]=await Promise.all([ctx.loadOcrWorker(),ctx.loadOcrWorker()]);
 assert.equal(a,b);assert.equal(created,2);
 const sizes=[],draws=[];
 ctx.document.createElement=()=>{const c={getContext:()=>({fillRect(){},drawImage(...args){draws.push(args.slice(1))}})};sizes.push(c);return c};
 const img={naturalWidth:4000,naturalHeight:3000,clientWidth:1000,offsetTop:750};
 ctx.state={engine:{pageSizes:[{w:1000,h:1500}],pageEls:[{querySelector:()=>({querySelectorAll:()=>[img]})}]}};
 const crop=ctx.buildRegionCanvas(0,{x1:100,y1:900,x2:400,y2:1000});
 assert.equal(crop.width,1280);assert.equal(sizes.length,1);
 assert.deepEqual(draws[0],[-360,-560,4000,3000]);
 assert.equal(await ctx.ocrRegionText(0,{x1:100,y1:900,x2:400,y2:1000}),'中文');
 assert.equal(sizes[1].width,0);
 const images=[];
 Object.assign(ctx,{Image:class{constructor(){this.style={};this.naturalWidth=600;images.push(this)}},
   pdfTargetW:()=>1600,nativePageUrl:()=>'',pdfIdxOf:()=>0,currentPdfLayer:()=>true,dropPdfBitmap(){}});
 ctx.document.createElement=()=>({style:{},appendChild(){}});
 ctx.state.pages=[{thumb:'ok',text:'ok'}];
 const pdf={mounted:new Set([0])};let mounts=0;
 const layer={replaceChildren(){mounts++}};
 const fail=ctx.tryNativePage(pdf,0,layer);images[0].onload();images[1].onerror();
 assert.equal(await fail,false);assert.equal(mounts,0);
 const success=ctx.tryNativePage(pdf,0,layer);images[3].onload();assert.equal(mounts,0);
 images[2].onload();assert.equal(await success,true);assert.equal(mounts,1);
 console.log('startup, OCR and PDF band replacement ALL PASS');
})().catch(e=>{console.error(e);process.exitCode=1});
