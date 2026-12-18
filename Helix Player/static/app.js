const $ = (id) => document.getElementById(id);
const audio = $('audio');
const materialTypes = { general: '通用材料', cet4: '四级', cet6: '六级', gaokao: '高考', practice: '拼接练习', talk: '演讲 / TED' };
const materialTypeLabel = (value) => materialTypes[value] || materialTypes.general;
try { const savedType = localStorage.getItem('helix-import-type'); if (materialTypes[savedType]) $('import-type').value = savedType; } catch {}
$('import-type').onchange = () => { try { localStorage.setItem('helix-import-type', $('import-type').value); } catch {} };
const seekSettings = { backSeconds: 10, forwardSeconds: 10 };
try {
  const saved = JSON.parse(localStorage.getItem('helix-seek-settings'));
  for (const key of Object.keys(seekSettings)) {
    if (Number.isInteger(saved?.[key]) && saved[key] >= 1 && saved[key] <= 600) seekSettings[key] = saved[key];
  }
} catch {}
let units = [], selected = null, selectionVersion = 0, uploading = false, noticeTimer;
const icons = () => window.lucide?.createIcons();
const time = (seconds) => {
  seconds = Number.isFinite(seconds) ? Math.floor(seconds) : 0;
  return `${Math.floor(seconds / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}`;
};
const size = (bytes) => `${(bytes / 1024 / 1024).toFixed(1)} MB`;
function notice(message) {
  $('notice').textContent = message; $('notice').hidden = false;
  clearTimeout(noticeTimer); noticeTimer = setTimeout(() => { $('notice').hidden = true; }, 5000);
}
async function api(path, options) {
  const response = await fetch(`/api/audio-units${path}`, options);
  if (!response.ok) {
    let message = '请求失败，请稍后重试';
    try { const body = await response.json(); if (typeof body.detail === 'string') message = body.detail; else if (Array.isArray(body.detail)) message = body.detail[0]?.msg || message; } catch {}
    throw new Error(message);
  }
  return response.status === 204 ? null : response.json();
}
function renderList() {
  $('unit-count').textContent = units.length;
  $('storage').textContent = `${units.length} 个材料 · ${size(units.reduce((total, unit) => total + unit.size_bytes, 0))}`;
  const query = $('search').value.trim().toLocaleLowerCase();
  const filterType = $('filter-type').value;
  const filtered = units.filter((unit) => (filterType === 'all' || unit.material_type === filterType)
    && `${unit.name} ${materialTypeLabel(unit.material_type)}`.toLocaleLowerCase().includes(query));
  $('unit-list').replaceChildren();
  if (!filtered.length) {
    const empty = document.createElement('p'); empty.className = 'library-empty';
    empty.textContent = query ? '没有匹配的材料' : '资料库还没有音频';
    $('unit-list').append(empty);
  }
  for (const unit of filtered) {
    const button = document.createElement('button');
    button.className = `unit-item${selected?.id === unit.id ? ' active' : ''}`;
    button.setAttribute('aria-pressed', selected?.id === unit.id ? 'true' : 'false');
    button.innerHTML = '<i data-lucide="file-audio"></i><span class="unit-copy"><strong></strong><small></small></span>';
    button.querySelector('strong').textContent = unit.name;
    button.querySelector('small').textContent = `${materialTypeLabel(unit.material_type)} · ${unit.original_filename.split('.').pop().toUpperCase()} · ${size(unit.size_bytes)}`;
    button.title = unit.name; button.onclick = () => selectUnit(unit.id);
    $('unit-list').append(button);
  }
  icons();
}
function updateControls() {
  const ready = !!selected && Number.isFinite(audio.duration) && audio.duration > 0;
  for (const id of ['play', 'back', 'forward', 'progress']) $(id).disabled = !ready;
  $('rename').disabled = !selected; $('delete').disabled = !selected;
  $('play').innerHTML = `<i data-lucide="${audio.paused ? 'play' : 'pause'}"></i>`;
  $('play').setAttribute('aria-label', audio.paused ? '播放' : '暂停');
  $('play-state').textContent = !selected ? '等待音频' : !ready ? '加载音频' : audio.paused ? '已暂停' : '正在播放';
  icons();
  updateSegmentControls();
}
function updateProgress() {
  const duration = Number.isFinite(audio.duration) ? audio.duration : 0;
  const fraction = duration ? audio.currentTime / duration : 0;
  $('progress').value = fraction * 100;
  $('current-time').textContent = time(audio.currentTime);
  $('duration').textContent = time(duration); $('full-duration').textContent = selected ? time(duration) : '--:--';
  [...$('waveform').children].forEach((bar, index, bars) => bar.classList.toggle('played', index / bars.length < fraction));
}
function renderSelected() {
  $('unit-title').textContent = selected?.name || '从一段听力开始';
  $('breadcrumb-name').textContent = selected?.name || '未选择材料';
  $('unit-meta').textContent = selected ? `${materialTypeLabel(selected.material_type)} · ${selected.original_filename} · ${size(selected.size_bytes)} · ${new Date(selected.created_at).toLocaleDateString('zh-CN')}` : '暂无音频';
  $('format-tag').textContent = selected?.original_filename.split('.').pop().toUpperCase() || 'AUDIO';
  updateProgress(); updateControls(); renderList(); renderSegments(); renderTranscript(); refreshMuse();
}
async function selectUnit(id) {
  const version = ++selectionVersion;
  try {
    const unit = await api(`/${id}`);
    if (version !== selectionVersion) return;
    clearSegmentPlayback(); audio.pause(); selected = unit; audio.src = unit.audio_url; audio.load();
    localStorage.setItem('helix-selected', id); renderSelected();
  } catch (error) { if (version === selectionVersion) notice(error.message); }
}
async function refresh() { units = await api(''); renderList(); }
async function upload(files) {
  if (uploading || !files.length) return;
  const materialType = $('import-type').value;
  uploading = true; $('import').disabled = true; let latest;
  try {
    for (const file of files) {
      notice(`正在导入 ${file.name}`);
      const form = new FormData(); form.append('file', file); form.append('material_type', materialType);
      try { latest = await api('', { method: 'POST', body: form }); }
      catch (error) { notice(`${file.name}：${error.message}`); }
    }
    await refresh();
    if (latest) { await selectUnit(latest.id); notice('音频已导入'); }
  } catch (error) { notice(error.message); }
  finally { uploading = false; $('import').disabled = false; $('upload').value = ''; }
}
$('import').onclick = () => $('upload').click();
$('upload').onchange = (event) => upload([...event.target.files]);
$('search').oninput = renderList;
$('filter-type').onchange = renderList;
$('play').onclick = async () => { if (audio.paused) { try { await audio.play(); } catch { notice('无法播放此音频，请检查文件格式'); } } else audio.pause(); };
for (const [direction, key, label] of [['back', 'backSeconds', '回退'], ['forward', 'forwardSeconds', '快进']]) {
  const input = $(`${direction}-seconds`);
  const button = $(direction);
  const renderSeekSetting = () => {
    input.value = seekSettings[key];
    button.querySelector('small').textContent = seekSettings[key];
    button.title = `${label} ${seekSettings[key]} 秒`;
    button.setAttribute('aria-label', button.title);
  };
  renderSeekSetting();
  input.onchange = () => {
    if (!input.checkValidity()) {
      notice('跳转秒数须为 1–600 的整数');
      renderSeekSetting();
      return;
    }
    seekSettings[key] = input.valueAsNumber;
    renderSeekSetting();
    try { localStorage.setItem('helix-seek-settings', JSON.stringify(seekSettings)); } catch {}
  };
}
$('back').onclick = () => { clearSegmentPlayback(); audio.currentTime = Math.max(0, audio.currentTime - seekSettings.backSeconds); };
$('forward').onclick = () => { clearSegmentPlayback(); audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + seekSettings.forwardSeconds); };
$('progress').oninput = () => { clearSegmentPlayback(); if (Number.isFinite(audio.duration)) audio.currentTime = $('progress').value / 100 * audio.duration; };
$('speed').onchange = () => { audio.playbackRate = Number($('speed').value); };
$('volume').oninput = () => { audio.volume = Number($('volume').value); audio.muted = false; renderVolume(); };
function renderVolume() { $('mute').innerHTML = `<i data-lucide="${audio.muted || !audio.volume ? 'volume-x' : 'volume-2'}"></i>`; $('mute').title = audio.muted ? '取消静音' : '静音'; $('mute').setAttribute('aria-label', $('mute').title); icons(); }
$('mute').onclick = () => { audio.muted = !audio.muted; renderVolume(); };
for (const event of ['loadedmetadata', 'durationchange', 'play', 'pause', 'ended', 'emptied']) audio.addEventListener(event, () => { updateControls(); updateProgress(); });
audio.addEventListener('loadedmetadata', () => { audio.playbackRate = Number($('speed').value); });
audio.addEventListener('timeupdate', updateProgress);
audio.addEventListener('error', () => { if (selected) { notice('浏览器无法解码此音频，建议使用 MP3 或 WAV'); $('play-state').textContent = '无法播放'; } });
$('rename').onclick = () => { $('unit-name').value = selected.name; $('unit-type').value = selected.material_type || 'general'; $('edit-dialog').showModal(); $('unit-name').focus(); };
$('cancel-edit').onclick = () => $('edit-dialog').close();
$('edit-form').onsubmit = async (event) => {
  event.preventDefault(); const id = selected.id; const name = $('unit-name').value.trim();
  if (!name) { $('unit-name').setCustomValidity('请输入材料名称'); $('unit-name').reportValidity(); return; }
  try { const unit = await api(`/${id}`, { method: 'PATCH', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name, material_type: $('unit-type').value }) }); if (selected?.id === id) selected = { ...selected, ...unit }; await refresh(); renderSelected(); $('edit-dialog').close(); }
  catch (error) { notice(error.message); }
};
$('unit-name').oninput = () => $('unit-name').setCustomValidity('');
$('delete').onclick = () => $('delete-dialog').showModal();
$('cancel-delete').onclick = () => $('delete-dialog').close();
$('delete-form').onsubmit = async (event) => {
  event.preventDefault(); const id = selected.id;
  try {
    await api(`/${id}`, { method: 'DELETE' }); ++selectionVersion;
    audio.pause(); audio.removeAttribute('src'); audio.load(); selected = null; localStorage.removeItem('helix-selected');
    await refresh(); renderSelected(); if (units.length) await selectUnit(units[0].id);
    $('delete-dialog').close(); notice('材料已删除');
  } catch (error) { notice(error.message); }
};
let dragDepth = 0;
document.addEventListener('dragenter', (event) => { if (event.dataTransfer.types.includes('Files')) { event.preventDefault(); dragDepth++; document.body.classList.add('dragging'); } });
document.addEventListener('dragover', (event) => event.preventDefault());
document.addEventListener('dragleave', () => { if (--dragDepth <= 0) document.body.classList.remove('dragging'); });
document.addEventListener('drop', (event) => { event.preventDefault(); dragDepth = 0; document.body.classList.remove('dragging'); upload([...event.dataTransfer.files]); });
// Neutral timeline ticks until waveform analysis is available.
for (let index = 0; index < 100; index++) { const bar = document.createElement('span'); bar.style.height = `${index % 10 === 0 ? 32 : index % 5 === 0 ? 22 : 12}px`; $('waveform').append(bar); }
document.addEventListener('DOMContentLoaded', async () => {
  icons(); updateControls();
  try { await refresh(); const saved = localStorage.getItem('helix-selected'); if (units.length) await selectUnit(units.find((unit) => unit.id === saved)?.id || units[0].id); }
  catch { notice('无法连接本地服务，请检查后端是否运行'); }
});
