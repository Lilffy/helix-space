// TimerPlugin 状态机离线验证：桩掉浏览器全局，手动驱动时间与 _tick
const fs = require('fs');
let now = 1_700_000_000_000;
Date.now = () => now;
const store = {};
global.localStorage = { getItem: k => (k in store ? store[k] : null), setItem: (k, v) => { store[k] = String(v); }, removeItem: k => { delete store[k]; } };
global.document = { querySelector: () => null, contains: () => false };
global.window = {};
global.navigator = {};
let toasts = [];
global.toast = m => toasts.push(m);
global.T = s => s;
global.closeSecond = () => {};
const code = fs.readFileSync(require('path').join(__dirname, 'timer-plugin.source.js'), 'utf8');
eval(code + '\n;global.TimerPlugin = TimerPlugin;');

let fails = 0;
const ck = (name, cond) => { console.log((cond ? 'PASS' : 'FAIL') + ' ' + name); if (!cond) fails++; };

// 1) 默认加载：25 分钟倒计时、未 engaged、签标签是 Timer
TimerPlugin._S = null;
let S = TimerPlugin._load();
ck('default 25min', S.durMs === 25 * 60000 && S.remainMs === 25 * 60000 && !S.running);
ck('rail idle label', TimerPlugin.railLabel() === 'Timer');

// 2) 设 1 分钟并开始：endAt = now + 60s，签显示 01:00
TimerPlugin._setDur(1);
TimerPlugin._startPause();
ck('running', S.running === true && S.endAt === now + 60000);
ck('rail shows 01:00', TimerPlugin.railLabel() === '01:00');

// 3) 走 30 秒：剩 00:30
now += 30000; TimerPlugin._tick();
ck('rail 00:30', TimerPlugin.railLabel() === '00:30');
ck('persisted running', JSON.parse(store['plugin.timer.state']).running === true);

// 4) 暂停：remain 冻结在 30s；再走 10 秒不变
TimerPlugin._startPause();
ck('paused remain 30s', S.running === false && S.remainMs === 30000);
now += 10000; TimerPlugin._tick();
ck('paused holds', TimerPlugin.railLabel() === '00:30');

// 5) 继续并走完：finish → done、toast、remain 0
TimerPlugin._startPause();
now += 31000; TimerPlugin._tick();
ck('finished done', S.done === true && S.running === false && S.remainMs === 0);
ck('toast Time up', toasts.includes('Time up'));
ck('rail done 00:00', TimerPlugin.railLabel() === '00:00');

// 6) 重置：回 01:00 待命、done 清除
TimerPlugin._reset();
ck('reset', S.done === false && S.remainMs === 60000 && TimerPlugin.railLabel() === 'Timer');

// 7) 正计时：走 65 秒显示 01:05，暂停累积不漂移
TimerPlugin._setMode('up');
TimerPlugin._startPause();
now += 65000; TimerPlugin._tick();
ck('stopwatch 01:05', TimerPlugin.railLabel() === '01:05');
TimerPlugin._startPause();
now += 60000; TimerPlugin._tick();
ck('stopwatch paused holds', TimerPlugin.railLabel() === '01:05');

// 8) 重启恢复：倒计时运行中存盘，新模块状态按 endAt 恢复；已过期则 done
TimerPlugin._setMode('down'); TimerPlugin._setDur(5); TimerPlugin._startPause();
TimerPlugin._S = null; // 模拟重启
S = TimerPlugin._load();
ck('restore running', S.running === true && S.endAt === now + 300000);
now += 301000;
TimerPlugin._S = null;
S = TimerPlugin._load();
ck('restore expired -> done', S.done === true && S.running === false);

// 9) v1.8.117 新形态：totalMs 跟随 _setDur；签面 HTML 收起只有环、展开有详情钮
TimerPlugin._setMode('down'); TimerPlugin._setDur(2);
ck('setDur sets totalMs', S.totalMs === 120000 && S.durMs === 120000);
TimerPlugin._tabOpen = false;
const h1 = TimerPlugin.railHTML();
ck('tab collapsed ring only', h1.includes('tm-fg') && !h1.includes('tm-detail')); ck('tab ring spectral', h1.includes('url(#tmsp')); ck('toggle icon spectral', TimerPlugin._toggleIcon(true).includes('linearGradient'));
TimerPlugin._tabOpen = true;
const h2 = TimerPlugin.railHTML();
ck('tab expanded has detail', h2.includes('tm-detail') && h2.includes('rt-name'));
TimerPlugin._tabOpen = false;

// 10) 从设定态开始会话：滚轮 0:01:30 -> total 90s、active、环满格
TimerPlugin._wheel = { h: 0, m: 1, s: 30 };
TimerPlugin._playFromSetup();
ck('setup play starts', S.running === true && S.active === true && S.totalMs === 90000);
ck('ring full at start', Math.abs(TimerPlugin._ringFrac() - 1) < 1e-9);
now += 45000; TimerPlugin._tick();
ck('ring half', Math.abs(TimerPlugin._ringFrac() - 0.5) < 0.01);

// 11) 修改本次计时：暂停 + 进编辑态
TimerPlugin._editSession();
ck('edit pauses + editMode', S.running === false && TimerPlugin._editMode === true);

// 12) 删除本次计时：active 清除、签回 Timer
TimerPlugin._deleteSession();
ck('delete clears session', S.active === false && TimerPlugin.railLabel() === 'Timer');
ck('delete toast', toasts.includes('Timer deleted'));

if (TimerPlugin._tickId) clearInterval(TimerPlugin._tickId);
console.log(fails === 0 ? 'ALL PASS' : fails + ' FAILURES');
process.exit(fails ? 1 : 0);
