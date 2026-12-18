'use strict';
const assert = require('node:assert/strict');
const vm = require('node:vm');
const read = name => require('node:fs').readFileSync(require('node:path').join(__dirname,'../src',name),'utf8');
const app = read('app.js');
function section(a,b) {
  const i=app.indexOf(a), j=app.indexOf(b,i+1);
  assert(i>=0 && j>i);
  return app.slice(i,j);
}
const db=new Map(), docs=new Map(), events=[], writes=[];
let fail=false, gate, failId;
const Store={
  async putPage(p){
    const snapshot=structuredClone(p);
    if (gate) await gate;
    if (fail || p.id === failId) throw new Error('IO');
    writes.push(p.id); db.set(p.id,snapshot);
  },
  async putDoc(d){docs.set(d.id,structuredClone(d));},
  async deletePage(id){db.delete(id);}
};
const a={id:'A',kind:'pdf'}, b={id:'B',kind:'pdf',thumb:'B'};
const state={doc:a,docs:[a,b],pages:['a','b'].map((id,idx)=>({id,idx,docId:'A',thumb:id,strokes:[]}))};
const ctx={state,Store,performance,setTimeout,clearTimeout,pushErr:k=>events.push(k),toast(){},UI_LANG:'en',
  inkDiag:{writes:0,failed:0,busy:0},document:{addEventListener(){}},addEventListener(){}};
ctx.window=ctx;
vm.runInNewContext(read('ink.js')+'\nthis.Engine=InkEngine;\n'+
  section('let docRequest =','async function openDoc(')+
  section('async function changePages(','async function addPage(')+
  'this.cb={'+section('    onSaveIssue:', '    onPage: (cur, total)')+'};',ctx);
const en=state.engine=Object.assign(Object.create(ctx.Engine.prototype),{
  doc:a,pages:state.pages,pageSizes:[{},{}],cb:ctx.cb,
  setDocument(doc,pages){this.doc=doc;this.pages=pages;}
});
(async()=>{
  const [first,second]=en.pages;
  first.strokes.push(1);en._save(0);en._save(0);en._save(1);
  state.doc=b;
  assert(await en._flushSave());
  assert.deepEqual(writes.sort(),['a','b']);
  assert.equal(docs.get('A').thumb,'a');assert.equal(b.thumb,'B');
  state.doc=a;
  let release;
  gate=new Promise(r=>release=r);
  en._save(0);
  const pending=en._flushSave();
  first.strokes.push(2);en._save(0);
  release();await pending;gate=null;
  assert.deepEqual(db.get('a').strokes,[1,2]);
  fail=true;en._save(1);
  assert.equal(await en._flushSave(),false);
  assert.equal(en._pageWrites.size,1);
  assert.equal(await ctx.changePages(1,[],true),false);
  assert.equal(en.pages.length,2);
  fail=false;assert(await en._flushSave());
  failId='b';
  assert.equal(await ctx.changePages(0,[{id:'z',docId:'A',idx:0,strokes:[]}]),false);
  failId=null;
  assert(!db.has('z'));assert.equal(db.get('a').idx,0);assert.equal(second.idx,1);
  second.strokes.push(3);en._save(1);
  assert(await ctx.changePages(1,[{id:'c',docId:'A',idx:1,strokes:[]}]));
  assert.equal(en.pages[2],second);
  assert.deepEqual(db.get('b').strokes,[3]);
  assert.equal(db.get('b').idx,2);
  en._save(2);assert(await ctx.changePages(2,[],true));
  await en._flushSave();assert(!db.has('b'));
  gate=new Promise(r=>release=r);
  en._save(0);const flight=en._flushSave();
  const retiring=en._retirePages([first]);
  release();await retiring;await flight;
  await Store.deletePage('a');en._save(0);await en._flushSave();
  assert(!db.has('a'));assert.equal(en._pageWrites.size,0);
  // Explicit pagehide flush takes precedence over an idle thumbnail callback.
  a.kind='notebook';
  let idle=false;
  ctx.requestIdleCallback=()=>{idle=true;return 1;};
  ctx.cancelIdleCallback=()=>{idle=false;};
  en.cb.onThumbPage=()=> 'preview';
  en._save(1);
  en._scheduleWrite(en._pageWrites.get('c'),0);
  await new Promise(r=>setTimeout(r,10));
  assert(idle);
  assert(await en._flushSave());
  assert(!idle);assert.equal(db.get('c').thumb,'preview');
  console.log('ALL PASS: per-page coalescing, owner, in-flight edit, retry, insert, delete and retirement');
})().catch(err=>{console.error(err);process.exit(1);});
