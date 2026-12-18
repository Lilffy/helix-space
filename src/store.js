'use strict';
/* 本地存储：IndexedDB。结构：
   folders: {id, name, color, parentId, createdAt}  // parentId null/缺失=根级（v1.8.66 多层嵌套）
   docs:    {id, folderId, title, kind:'notebook', pageSize:'A4'|'B5', createdAt, updatedAt}
   pages:   {id, docId, idx, template, spacing, strokes:[], thumb:'data:image/svg+xml,...'}
   页面按 (docId, idx) 组织；删页/换序时重写 idx。
*/
const Store = (() => {
  let dbPromise = null;
  function openReq(version) {
    return new Promise((resolve, reject) => {
      const req = indexedDB.open('notesdb', version);
      let settled = false;
      const timer = setTimeout(() => { if (!settled) { settled = true; window.__dbBlocked = true; reject(new Error('db-timeout')); } }, 3000);
      req.onupgradeneeded = () => {
        const db = req.result;
        if (!db.objectStoreNames.contains('folders')) db.createObjectStore('folders', { keyPath: 'id' });
        if (!db.objectStoreNames.contains('docs')) db.createObjectStore('docs', { keyPath: 'id' });
        if (!db.objectStoreNames.contains('pages')) {
          const pages = db.createObjectStore('pages', { keyPath: 'id' });
          pages.createIndex('byDoc', 'docId', { unique: false });
        }
        if (!db.objectStoreNames.contains('files')) db.createObjectStore('files', { keyPath: 'id' });
        if (!db.objectStoreNames.contains('pagecache')) {
          const pc = db.createObjectStore('pagecache', { keyPath: 'id' });
          pc.createIndex('byDoc', 'docId', { unique: false });
        }
        if (!db.objectStoreNames.contains('qa')) {
          const qa = db.createObjectStore('qa', { keyPath: 'id' });
          qa.createIndex('byDoc', 'docId', { unique: false });
        }
      };
      req.onsuccess = () => {
        if (settled) { try { req.result.close(); } catch (e) {} return; }
        settled = true; clearTimeout(timer);
        const db = req.result;
        db.onversionchange = () => { try { db.close(); } catch (e) {} dbPromise = null; };
        resolve(db);
      };
      req.onerror = () => { if (!settled) { settled = true; clearTimeout(timer); reject(req.error); } };
      req.onblocked = () => { window.__dbBlocked = true; if (!settled) { settled = true; clearTimeout(timer); reject(new Error('db-blocked')); } };
    });
  }
  function open() {
    if (dbPromise) return dbPromise;
    dbPromise = (async () => {
      try { return await openReq(4); }
      catch (e) {
        // v4 被旧连接阻塞/超时：先用 v3 兼容打开（除 QA 库外功能齐全），下次启动再试升级
        try { const db = await openReq(3); window.__dbFallback = true; return db; }
        catch (e2) { return await openReq(4); }
      }
    })();
    return dbPromise;
  }
  async function tx(storeNames, mode, fn) {
    const db = await open();
    return new Promise((resolve, reject) => {
      const t = db.transaction(storeNames, mode);
      const stores = {};
      for (const n of [].concat(storeNames)) stores[n] = t.objectStore(n);
      let result;
      Promise.resolve(fn(stores)).then(r => { result = r; });
      t.oncomplete = () => resolve(result);
      t.onerror = () => reject(t.error);
      t.onabort = () => reject(t.error || new Error('tx abort'));
    });
  }
  const reqP = req => new Promise((res, rej) => { req.onsuccess = () => res(req.result); req.onerror = () => rej(req.error); });
  const uid = () => Date.now().toString(36) + Math.random().toString(36).slice(2, 8);

  async function listFolders() {
    const db = await open();
    const all = await reqP(db.transaction('folders').objectStore('folders').getAll());
    return all.sort((a, b) => a.createdAt - b.createdAt);
  }
  async function putFolder(f) { return tx('folders', 'readwrite', s => reqP(s.folders.put(f))); }
  async function deleteFolder(id) {
    // 文档回落未分类
    const docs = await listDocs();
    await tx(['folders', 'docs'], 'readwrite', async s => {
      await reqP(s.folders.delete(id));
      for (const d of docs) if (d.folderId === id) { d.folderId = null; await reqP(s.docs.put(d)); }
    });
  }
  async function listDocs() {
    const db = await open();
    const all = await reqP(db.transaction('docs').objectStore('docs').getAll());
    return all.sort((a, b) => b.updatedAt - a.updatedAt);
  }
  async function putDoc(d) { return tx('docs', 'readwrite', s => reqP(s.docs.put(d))); }
  async function deleteDoc(id) {
    const pages = await listPages(id);
    const cacheKeys = await listPageCacheKeys(id);
    const qas = await listQa(id);
    const db0 = await open();
    const storeList = ['docs', 'pages', 'files', 'pagecache'].filter(n => db0.objectStoreNames.contains(n));
    if (db0.objectStoreNames.contains('qa')) storeList.push('qa');
    const t0 = Date.now();
    await tx(storeList, 'readwrite', async s => {
      const jobs = [reqP(s.docs.delete(id))];
      for (const p of pages) jobs.push(reqP(s.pages.delete(p.id)));
      if (s.files) jobs.push(reqP(s.files.delete(id)));
      if (s.pagecache) for (const k of cacheKeys) jobs.push(reqP(s.pagecache.delete(k)));
      if (s.qa) for (const q of qas) jobs.push(reqP(s.qa.delete(q.id)));
      await Promise.all(jobs);
    });
    try { window.__delStat = 'Last delete: pages=' + pages.length + ' cache=' + cacheKeys.length + ' qa=' + qas.length + ' in ' + (Date.now() - t0) + 'ms'; } catch (e) {}
  }
  /* 页位图缓存：每篇文档最多留 90 页，超出删最久没用的 */
  const PAGE_CACHE_MAX = 90;
  async function listQa(docId) {
    try {
      const db = await open();
      if (!db.objectStoreNames.contains('qa')) return [];
      const all = await reqP(db.transaction('qa').objectStore('qa').index('byDoc').getAll(docId));
      return all.sort((a, b) => a.ts - b.ts);
    } catch (e) { return []; }
  }
  async function putQa(rec) { try { return await tx('qa', 'readwrite', s => reqP(s.qa.put(rec))); } catch (e) {} }
  async function deleteQa(id) { try { return await tx('qa', 'readwrite', s => reqP(s.qa.delete(id))); } catch (e) {} }

  async function putPageCache(docId, idx, blob) {
    const rec = { id: docId + ':' + idx, docId, idx, blob, ts: Date.now() };
    await tx('pagecache', 'readwrite', s => reqP(s.pagecache.put(rec)));
    const all = await listPageCacheMeta(docId);
    if (all.length > PAGE_CACHE_MAX) {
      all.sort((a, b) => a.ts - b.ts);
      const drop = all.slice(0, all.length - PAGE_CACHE_MAX);
      await tx('pagecache', 'readwrite', async s => { for (const d of drop) await reqP(s.pagecache.delete(d.id)); });
    }
  }
  async function getPageCache(docId, idx) {
    const db = await open();
    return reqP(db.transaction('pagecache').objectStore('pagecache').get(docId + ':' + idx));
  }
  async function listPageCacheMeta(docId) {
    const db = await open();
    const idxo = db.transaction('pagecache').objectStore('pagecache').index('byDoc');
    return reqP(idxo.getAll(docId));
  }
  async function listPageCacheKeys(docId) {
    const db = await open();
    const idxo = db.transaction('pagecache').objectStore('pagecache').index('byDoc');
    return reqP(idxo.getAllKeys(docId));
  }
  async function putFile(docId, blob) {
    return tx('files', 'readwrite', s => reqP(s.files.put({ id: docId, blob, size: blob.size || 0 })));
  }
  async function getFile(docId) {
    const db = await open();
    return reqP(db.transaction('files').objectStore('files').get(docId));
  }
  async function listPages(docId) {
    const db = await open();
    const idx = db.transaction('pages').objectStore('pages').index('byDoc');
    const all = await reqP(idx.getAll(docId));
    return all.sort((a, b) => a.idx - b.idx);
  }
  async function putPage(p) {
    // 存盘时剥掉运行时缓存字段（包围盒/路径缓存），别让它们进 IndexedDB
    const clean = { ...p, strokes: (p.strokes || []).map(st => { const c = { ...st }; delete c._bb; delete c._svg; return c; }) };
    return tx('pages', 'readwrite', s => reqP(s.pages.put(clean)));
  }
  async function deletePage(id) { return tx('pages', 'readwrite', s => reqP(s.pages.delete(id))); }

  return { uid, listFolders, putFolder, deleteFolder, listDocs, putDoc, deleteDoc, listPages, putPage, deletePage, putFile, getFile, putPageCache, getPageCache, listPageCacheMeta, listQa, putQa, deleteQa };
})();
