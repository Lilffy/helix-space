'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const src = fs.readFileSync(require('node:path').join(__dirname, '../src/app.js'), 'utf8');
const start = src.indexOf('const inkDiag ='), end = src.indexOf('function openAiSettings()', start);
assert(start > 0 && end > start);
let shared = 0;
const doc = {kind:'pdf',title:'privateTitle',id:1};
const engine = {doc,curPage:8,scale:5,pages:Array(9).fill({strokes:[{pts:['privateStroke']}]}),
  history:[],redoStack:[],_suspended:new Set()};
const ctx = {APP_VER:'test', state:{doc,engine,docs:[doc],folders:[]}, devicePixelRatio:2,
  innerWidth:900,innerHeight:600,SP:{},SP2:{},pdfCtx:null,penModeIsCap:()=>false,
  localStorage:{getItem:()=>JSON.stringify([{ctx:'vtest｜privateTitle',n:1,t:123,kind:'error',msg:'privateMessage',stack:'privateStack app.js:17:9'}])},
  __lastZoom:'oldScale',NotesBridge:{inkReport:()=> 'mock',shareTextFile(name,txt){
    shared++; ctx.txt=txt; ctx.name=name; return 'provider';
  }},toast(){}};
ctx.window=ctx;
vm.runInNewContext(src.slice(start,end),ctx);
for(let i=1;i<=55;i++)ctx.__inkDiag.record({seq:i,commit:i===1?120:i});
ctx.shareDiagDirect();
assert.equal(shared,1);
assert.match(ctx.name,/\.txt$/);
for (const s of ['page=9/9 scale=5','oldScale','sessionMax=120','n=50','app.js:17:9','p95=53']) assert(ctx.txt.includes(s),s);
assert(!ctx.txt.includes('private'));
assert.equal(ctx.__inkDiag.rows[0].seq,6);
ctx.localStorage.getItem=()=>'{';
ctx.state.doc=null;
delete ctx.NotesBridge.inkReport;
ctx.shareDiagDirect();
assert.equal(shared,2);
assert.match(ctx.txt,/Device: unavailable/);
assert.match(ctx.txt,/kind=none/);
console.log('ALL PASS: one-tap share, current vs previous, bounded samples, privacy, partial report');
