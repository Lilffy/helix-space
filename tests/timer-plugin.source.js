// TimerPlugin 插件源码（与 app.js 内联版一致的独立模块形态，v1.8.118）
// 供 test-timer.js 离线验证状态机使用；改插件时请同步此文件与 app.js 内联版。


const ICON_PLUGIN_TIMER = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="13" r="7.2"/><path d="M12 9.4V13l2.6 1.8"/><path d="M9.5 2.8h5"/></svg>';
const TM_PLAY_SVG = '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M8 5.2v13.6c0 .9 1 1.5 1.8 1L20 13a1.15 1.15 0 0 0 0-2L9.8 4.2C9 3.7 8 4.3 8 5.2z"/></svg>';
const TM_PAUSE_SVG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round"><path d="M9 5v14M15 5v14"/></svg>';
const TM_TRASH_SVG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 7h16"/><path d="M9.5 7V4.8A.8.8 0 0 1 10.3 4h3.4a.8.8 0 0 1 .8.8V7"/><path d="M6.5 7l.9 12.2A1.8 1.8 0 0 0 9.2 21h5.6a1.8 1.8 0 0 0 1.8-1.8L17.5 7"/><path d="M10 11v6M14 11v6"/></svg>';
const TM_EDIT_SVG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 20l1.2-4.2L16.6 4.4a2.05 2.05 0 0 1 2.9 2.9L8.1 18.7 4 20z"/><path d="M14.8 6.2l2.9 2.9"/></svg>';
const TM_SLIDERS_SVG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><path d="M4 7h16M4 12h16M4 17h16"/><circle cx="9" cy="7" r="2.1" fill="#fff"/><circle cx="15" cy="12" r="2.1" fill="#fff"/><circle cx="8" cy="17" r="2.1" fill="#fff"/></svg>';
const TM_TAB_SVG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M8 6h11.2L15.4 12l3.8 6H8a6 6 0 0 1 0-12z"/></svg>';
/* 计时器插件（v1.8.116 建，v1.8.117 改形态）：引擎状态挂模块对象，面板关掉照走。
   侧边签不用普通白签：收起时无底色、只露一枚环形进度（Rail 钩子 railHTML/
   railClick/railPaint）；点签展开出剩余时间 + 详情钮，详情钮才打开插件面板；
   面板分设定态（时:分:秒滚轮 + 预设片 + 大播放钮）与会话态（圆环 + 总时长 +
   删除/修改/暂停），样式对齐系统时钟 Timer。状态存 plugin.timer.state。 */
const TimerPlugin = {
  manifest: { id: 'timer', name: 'Timer', version: '1.2.0', author: 'Helix', permissions: ['storage'] },
  icon: ICON_PLUGIN_TIMER,
  _S: null, _ui: null, _tickId: null, _ac: null, _tabOpen: false, _editMode: false, _wheel: { h: 0, m: 25, s: 0 }, _bodyEl: null, _host: null,
  _load() {
    if (this._S) return this._S;
    let s = null;
    try { const v = localStorage.getItem('plugin.timer.state'); if (v) s = JSON.parse(v); } catch (e) {}
    this._S = Object.assign({ mode: 'down', durMs: 25 * 60000, totalMs: 25 * 60000, remainMs: 25 * 60000, endAt: 0, elapsedMs: 0, startAt: 0, running: false, done: false, active: false }, s || {});
    const S = this._S;
    if (!s || s.totalMs == null) S.totalMs = S.durMs;
    if (S.running) S.active = true;
    if (S.running && S.mode === 'down' && Date.now() >= S.endAt) { S.running = false; S.remainMs = 0; S.done = true; }
    if (S.running) this._ensureTick();
    return S;
  },
  _save() { try { localStorage.setItem('plugin.timer.state', JSON.stringify(this._S)); } catch (e) {} },
  _dispMs() {
    const S = this._S, now = Date.now();
    if (S.mode === 'down') return S.running ? Math.max(0, S.endAt - now) : S.remainMs;
    return S.running ? S.elapsedMs + (now - S.startAt) : S.elapsedMs;
  },
  _engaged() { const S = this._S; return S.running || S.done || (S.mode === 'down' ? S.remainMs < S.durMs : S.elapsedMs > 0); },
  _p2(x) { return String(x).padStart(2, '0'); },
  _fmt(ms) {
    const S = this._S;
    const s = S.mode === 'down' ? Math.ceil(ms / 1000) : Math.floor(ms / 1000);
    const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), ss = s % 60;
    return h > 0 ? h + ':' + this._p2(m) + ':' + this._p2(ss) : this._p2(m) + ':' + this._p2(ss);
  },
  _fmtHMS(ms, ceil) {
    const s = ceil ? Math.ceil(ms / 1000) : Math.floor(ms / 1000);
    return this._p2(Math.floor(s / 3600)) + ':' + this._p2(Math.floor((s % 3600) / 60)) + ':' + this._p2(s % 60);
  },
  _totalLabel() {
    const S = this._S;
    if (S.mode === 'up') return T('Stopwatch');
    const t = S.totalMs, h = Math.floor(t / 3600000), m = Math.floor((t % 3600000) / 60000), s = Math.floor((t % 60000) / 1000);
    const parts = h ? (h + ' h' + (m ? ' ' + m + ' min' : '')) : (m ? (m + ' min' + (s ? ' ' + s + ' s' : '')) : (s + ' s'));
    return T('Total') + ' ' + parts;
  },
  _ringFrac() {
    const S = this._S;
    if (S.mode === 'down') {
      if (!this._engaged()) return 1;
      return S.totalMs > 0 ? Math.max(0, Math.min(1, this._dispMs() / S.totalMs)) : 0;
    }
    return (this._dispMs() % 60000) / 60000;
  },
  _ringColor() { const S = this._S; return S.done ? '#dc2626' : (this._engaged() ? '#0d9488' : '#d6d3d1'); },
  _specStops() { return '<stop offset="0" stop-color="#fddeef"/><stop offset=".28" stop-color="#fef6d3"/><stop offset=".52" stop-color="#c8f6e4"/><stop offset=".76" stop-color="#d6e9fe"/><stop offset="1" stop-color="#e9e3fd"/>'; },
  _nextGid() { this._gseq = (this._gseq || 0) + 1; return 'tmsp' + this._gseq; },
  _toggleIcon(running) {
    const gid = this._nextGid();
    const defs = '<defs><linearGradient id="' + gid + '" x1="0" y1="0" x2="1" y2="1">' + this._specStops() + '</linearGradient></defs>';
    return running
      ? '<svg viewBox="0 0 24 24" fill="none" stroke="url(#' + gid + ')" stroke-width="2.6" stroke-linecap="round">' + defs + '<path d="M9 5v14M15 5v14"/></svg>'
      : '<svg viewBox="0 0 24 24" fill="url(#' + gid + ')">' + defs + '<path d="M8 5.2v13.6c0 .9 1 1.5 1.8 1L20 13a1.15 1.15 0 0 0 0-2L9.8 4.2C9 3.7 8 4.3 8 5.2z"/></svg>';
  },
  railLabel() { const S = this._load(); return this._engaged() ? this._fmt(this._dispMs()) : 'Timer'; },
  railHTML() {
    const S = this._load();
    const C = 50.27, frac = this._ringFrac(), gid = this._nextGid();
    const ring = `<svg class="tm-ring" viewBox="0 0 22 22"><defs><linearGradient id="${gid}" x1="0" y1="0" x2="1" y2="1">${this._specStops()}</linearGradient></defs><circle cx="11" cy="11" r="8" fill="none" stroke="#e7e5e4" stroke-width="2.6"/><circle class="tm-fg" data-gid="${gid}" cx="11" cy="11" r="8" fill="none" stroke="${S.done ? '#dc2626' : 'url(#' + gid + ')'}" stroke-width="2.6" stroke-linecap="round" stroke-dasharray="${C}" stroke-dashoffset="${(C * (1 - frac)).toFixed(2)}" transform="rotate(-90 11 11)"/></svg>`;
    if (!this._tabOpen) return ring;
    const label = this._engaged() ? this._fmt(this._dispMs()) : 'Timer';
    return ring + `<span class="rt-name">${label}</span><button class="tm-detail">${TM_SLIDERS_SVG}</button>`;
  },
  railPaint(d) {
    const S = this._load();
    d.classList.add('tm-tab');
    d.classList.toggle('tm-mini', !this._tabOpen);
    d.classList.toggle('tm-wide', !!this._tabOpen);
    d.classList.toggle('tm-done', !!S.done);
    d.classList.toggle('tm-run', !!S.running);
    const btn = d.querySelector('.tm-detail');
    if (btn) btn.addEventListener('click', e => { e.stopPropagation(); if (SP.open) closeSecond(); openPlugin('timer'); });
    requestAnimationFrame(() => { window.__tmDiag = 'tab ' + (this._tabOpen ? 'wide' : 'mini') + ' w=' + d.offsetWidth + ' railOpen=' + (typeof Rail !== 'undefined' ? String(Rail.open) : '?'); });
  },
  railClick() {
    if (SP.open && SP.pluginId === 'timer') { closeSecond(); return; }
    this._tabOpen = !this._tabOpen;
    window.__tmDiag = 'click->' + (this._tabOpen ? 'open' : 'shut') + ' ' + new Date().toLocaleTimeString();
    if (window.__rail) { try { Rail.render(); } catch (e) {} }
  },
  _ensureTick() { if (this._tickId) return; this._tickId = setInterval(() => this._tick(), 200); },
  _tick() {
    const S = this._S; if (!S) return;
    if (S.mode === 'down' && S.running && Date.now() >= S.endAt) this._finish();
    this._paint();
    if (!S.running && !S.done && this._tickId) { clearInterval(this._tickId); this._tickId = null; }
  },
  _finish() {
    const S = this._S;
    S.running = false; S.remainMs = 0; S.done = true; this._save();
    this._beep();
    try { if (navigator.vibrate) navigator.vibrate(200); } catch (e) {}
    toast(T('Time up'));
    if (window.__rail) { try { Rail.render(); } catch (e) {} }
  },
  _beep() {
    try {
      const Ctx = window.AudioContext || window.webkitAudioContext; if (!Ctx) return;
      const ctx = this._ac || (this._ac = new Ctx());
      if (ctx.state === 'suspended') ctx.resume();
      const t0 = ctx.currentTime + 0.02;
      [0, 0.24, 0.48].forEach(off => {
        const o = ctx.createOscillator(), g = ctx.createGain();
        o.type = 'sine'; o.frequency.value = 880;
        g.gain.setValueAtTime(0.0001, t0 + off);
        g.gain.exponentialRampToValueAtTime(0.22, t0 + off + 0.02);
        g.gain.exponentialRampToValueAtTime(0.0001, t0 + off + 0.19);
        o.connect(g); g.connect(ctx.destination);
        o.start(t0 + off); o.stop(t0 + off + 0.21);
      });
    } catch (e) {}
  },
  _warmAudio() { try { const Ctx = window.AudioContext || window.webkitAudioContext; if (Ctx) { const ctx = this._ac || (this._ac = new Ctx()); if (ctx.state === 'suspended') ctx.resume(); } } catch (e) {} },
  _paint() { this._paintPanel(); this._paintRail(); },
  _paintRail() {
    const d = document.querySelector('.rail-tab[data-plug="timer"]'); if (!d) return;
    const fg = d.querySelector('.tm-fg');
    if (fg) { const C = 50.27; fg.setAttribute('stroke-dashoffset', (C * (1 - this._ringFrac())).toFixed(2)); fg.setAttribute('stroke', this._S.done ? '#dc2626' : 'url(#' + (fg.dataset.gid || '') + ')'); }
    const nm = d.querySelector('.rt-name'); if (nm && this._engaged()) nm.textContent = this._fmt(this._dispMs());
    d.classList.toggle('tm-done', !!this._S.done);
    d.classList.toggle('tm-run', !!this._S.running);
  },
  _paintPanel() {
    const ui = this._ui, S = this._S;
    if (!ui || !S || !document.contains(ui.root)) return;
    if (ui.view === 'session') {
      const ms = this._dispMs();
      ui.bigtime.textContent = this._fmtHMS(ms, S.mode === 'down');
      ui.bigtime.classList.toggle('tm-done-txt', !!S.done);
      ui.total.textContent = this._totalLabel();
      const C = 653.45;
      ui.sfg.setAttribute('stroke-dashoffset', (C * (1 - this._ringFrac())).toFixed(2));
      ui.sfg.setAttribute('stroke', S.done ? '#dc2626' : 'url(#' + (ui.sfg.dataset.gid || '') + ')');
      if (ui._lastRun !== S.running) { ui._lastRun = S.running; ui.toggle.innerHTML = this._toggleIcon(S.running); }
    }
  },
  _startPause() {
    const S = this._S, now = Date.now();
    this._warmAudio();
    if (S.done && S.mode === 'down') { S.done = false; S.remainMs = S.totalMs; }
    if (S.running) {
      if (S.mode === 'down') S.remainMs = Math.max(0, S.endAt - now); else S.elapsedMs += now - S.startAt;
      S.running = false;
    } else {
      if (S.mode === 'down') { if (S.remainMs <= 0) S.remainMs = S.durMs; S.endAt = now + S.remainMs; }
      else S.startAt = now;
      S.running = true; S.active = true;
      this._ensureTick();
    }
    this._save(); this._paint();
    if (window.__rail) { try { Rail.render(); } catch (e) {} }
  },
  _reset() {
    const S = this._S;
    S.running = false; S.done = false; S.active = false;
    if (S.mode === 'down') S.remainMs = S.durMs; else S.elapsedMs = 0;
    this._save(); this._paint();
  },
  _setDur(min) {
    const S = this._S;
    if (!isFinite(min) || min <= 0) return;
    S.durMs = Math.round(min * 60000); S.totalMs = S.durMs; S.done = false;
    if (S.mode === 'down') { S.remainMs = S.durMs; if (S.running) S.endAt = Date.now() + S.remainMs; }
    this._save(); this._paint();
  },
  _setMode(m) {
    const S = this._S;
    if (S.mode === m) return;
    S.mode = m; S.running = false; S.done = false; S.active = false; this._editMode = false;
    if (m === 'down') S.remainMs = S.durMs; else S.elapsedMs = 0;
    this._save(); this._paint();
  },
  _deleteSession() {
    const S = this._S;
    S.running = false; S.done = false; S.active = false; this._editMode = false;
    if (S.mode === 'down') { S.durMs = S.totalMs; S.remainMs = S.durMs; } else S.elapsedMs = 0;
    this._save(); this._paint();
    toast(T('Timer deleted'));
    this._rerender();
    if (window.__rail) { try { Rail.render(); } catch (e) {} }
  },
  _editSession() {
    const S = this._S, now = Date.now();
    if (S.running) { if (S.mode === 'down') S.remainMs = Math.max(0, S.endAt - now); else S.elapsedMs += now - S.startAt; S.running = false; this._save(); }
    this._editMode = true;
    this._paint();
    this._rerender();
  },
  _playFromSetup() {
    const S = this._S, now = Date.now();
    this._warmAudio();
    if (S.mode === 'down') {
      const total = ((this._wheel.h * 3600) + (this._wheel.m * 60) + this._wheel.s) * 1000;
      if (total <= 0) { toast(T('Set a time first')); return; }
      S.durMs = total; S.totalMs = total; S.remainMs = total;
    } else S.elapsedMs = 0;
    S.done = false; S.active = true; this._editMode = false;
    if (S.mode === 'down') S.endAt = now + S.remainMs; else S.startAt = now;
    S.running = true;
    this._ensureTick();
    this._save(); this._paint();
    this._rerender();
    if (window.__rail) { try { Rail.render(); } catch (e) {} }
  },
  _rerender() { if (this._bodyEl) { try { this.render(this._bodyEl, this._host); } catch (e) {} } },
  onClose() { this._ui = null; this._bodyEl = null; this._host = null; },
  render(body, host) {
    const S = this._load();
    this._bodyEl = body; this._host = host;
    const $q = s2 => body.querySelector(s2);
    const inSession = (S.active || S.done) && !this._editMode;
    if (inSession) {
      const sgid = this._nextGid();
      body.innerHTML = `
      <section class="ec-card">
        <div class="ec-card-title">${T('Timer')}</div>
        <div class="tm-ringwrap">
          <svg viewBox="0 0 248 248"><defs><linearGradient id="${sgid}" x1="0" y1="0" x2="1" y2="1">${this._specStops()}</linearGradient></defs><circle cx="124" cy="124" r="104" fill="none" stroke="#e7e5e4" stroke-width="5"/><circle id="tm-sfg" data-gid="${sgid}" cx="124" cy="124" r="104" fill="none" stroke="url(#${sgid})" stroke-width="5" stroke-linecap="round" stroke-dasharray="653.45" stroke-dashoffset="0" transform="rotate(-90 124 124)"/></svg>
          <div class="tm-ringcenter"><div class="tm-bigtime" id="tm-bigtime">--:--:--</div><div class="tm-total" id="tm-total"></div></div>
        </div>
        <div class="tm-rrow">
          <button class="tm-rbtn" id="tm-del">${TM_TRASH_SVG}</button>
          ${S.mode === 'down' ? `<button class="tm-rbtn" id="tm-edit">${TM_EDIT_SVG}</button>` : ''}
          <button class="tm-rbtn main" id="tm-toggle">${TM_PAUSE_SVG}</button>
          <button class="tm-rbtn" id="tm-collapse">${TM_TAB_SVG}</button>
        </div>
      </section>`;
      this._ui = { view: 'session', root: body, bigtime: $q('#tm-bigtime'), total: $q('#tm-total'), sfg: $q('#tm-sfg'), toggle: $q('#tm-toggle') };
      $q('#tm-toggle').onclick = () => this._startPause();
      $q('#tm-del').onclick = () => this._deleteSession();
      const ed = $q('#tm-edit'); if (ed) ed.onclick = () => this._editSession();
      $q('#tm-collapse').onclick = () => { closeSecond(); toast(T('Timer keeps running on its tab')); };
      this._paint();
      return;
    }
    const initMs = this._editMode ? S.totalMs : S.durMs;
    this._wheel = { h: Math.floor(initMs / 3600000) % 24, m: Math.floor(initMs / 60000) % 60, s: Math.floor(initMs / 1000) % 60 };
    const PRESETS = [60000, 300000, 600000, 900000, 1500000, 2400000, 3600000, 7200000];
    body.innerHTML = `
      <section class="ec-card">
        <div class="ec-card-title">${T('Timer')}</div>
        <div class="seg tm-seg" id="tm-mode">
          <button data-m="down">${T('Countdown')}</button><button data-m="up">${T('Stopwatch')}</button>
        </div>
        <div id="tm-downbox" ${S.mode === 'down' ? '' : 'hidden'}>
          <div class="tm-wheels" id="tm-wheels"></div>
          <div class="tm-chips" id="tm-chips">${PRESETS.map(ms => `<button class="tm-chip" data-ms="${ms}">${this._fmtHMS(ms, false)}</button>`).join('')}</div>
        </div>
        <div id="tm-upbox" ${S.mode === 'up' ? '' : 'hidden'}><div class="tm-zero">00:00:00</div></div>
        <button class="tm-play" id="tm-play">${this._toggleIcon(false)}</button>
        <div class="tm-rrow"><button class="tm-rbtn" id="tm-collapse2">${TM_TAB_SVG}</button></div>
      </section>`;
    this._ui = { view: 'setup', root: body };
    body.querySelectorAll('#tm-mode button').forEach(b => {
      b.classList.toggle('active', b.dataset.m === S.mode);
      b.onclick = () => { this._setMode(b.dataset.m); this._rerender(); };
    });
    if (S.mode === 'down') this._buildWheels(body);
    body.querySelectorAll('.tm-chip').forEach(c => { c.onclick = () => this._wheelsTo(+c.dataset.ms); });
    $q('#tm-play').onclick = () => this._playFromSetup();
    const cp2 = $q('#tm-collapse2'); if (cp2) cp2.onclick = () => { closeSecond(); toast(T('Timer keeps running on its tab')); };
    this._paintChips(body);
  },
  _paintChips(body) {
    const total = ((this._wheel.h * 3600) + (this._wheel.m * 60) + this._wheel.s) * 1000;
    body.querySelectorAll('.tm-chip').forEach(c => c.classList.toggle('on', +c.dataset.ms === total));
  },
  _buildWheels(body) {
    const wrap = body.querySelector('#tm-wheels'); if (!wrap) return;
    const H = 44;
    const units = [{ u: 'h', base: 24 }, { u: 'm', base: 60 }, { u: 's', base: 60 }];
    wrap.innerHTML = units.map((cfg, i) => `${i ? '<span class="tm-colon">:</span>' : ''}<div class="tm-wheel" data-u="${cfg.u}" data-base="${cfg.base}">${[0, 1, 2].map(() => Array.from({ length: cfg.base }, (_, v) => `<div class="tm-witem" data-v="${v}">${String(v).padStart(2, '0')}</div>`).join('')).join('')}</div>`).join('');
    wrap.querySelectorAll('.tm-wheel').forEach(w => {
      const base = +w.dataset.base, u = w.dataset.u;
      const settle = () => {
        let idx = Math.round(w.scrollTop / H);
        const val = ((idx % base) + base) % base;
        if (idx < base) { w.scrollTop += base * H; idx += base; }
        else if (idx >= 2 * base) { w.scrollTop -= base * H; idx -= base; }
        this._wheel[u] = val;
        w.querySelectorAll('.tm-witem').forEach((it, gi) => it.classList.toggle('sel', gi === idx));
        this._paintChips(body);
      };
      w._settle = settle;
      w.addEventListener('scroll', () => { clearTimeout(w._st); w._st = setTimeout(settle, 120); }, { passive: true });
      w.querySelectorAll('.tm-witem').forEach((it, gi) => { it.onclick = () => w.scrollTo({ top: gi * H, behavior: 'smooth' }); });
      requestAnimationFrame(() => { w.scrollTop = (base + this._wheel[u]) * H; settle(); });
    });
  },
  _wheelsTo(ms) {
    const body = this._bodyEl; if (!body) return;
    this._wheel = { h: Math.floor(ms / 3600000) % 24, m: Math.floor(ms / 60000) % 60, s: Math.floor(ms / 1000) % 60 };
    body.querySelectorAll('.tm-wheel').forEach(w => {
      const base = +w.dataset.base, u = w.dataset.u;
      w.scrollTo({ top: (base + this._wheel[u]) * 44, behavior: 'smooth' });
      clearTimeout(w._st); w._st = setTimeout(() => { if (w._settle) w._settle(); }, 350);
    });
    this._paintChips(body);
  }
};
