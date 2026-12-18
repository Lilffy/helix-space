let activeSegment = null, editingSegment = null, editingUnit = null, segmentBusy = false, pendingSegments = null;
function associatedQuestions(segment) {
  if (!segment.id) return [];
  return [...new Set((selected?.question_markers || []).filter((marker) => marker.segment_id === segment.id).map((marker) => marker.question_number))].sort((left, right) => left - right);
}
function questions(segment) {
  if (segment.kind === 'exam_intro') return '考试说明';
  if (segment.kind === 'section_intro') return '题型介绍';
  if (segment.part === 'body') return '正文';
  if (segment.part === 'prompt') return '题前提示';
  if (segment.question_start != null) return segment.question_start === segment.question_end ? `Q${segment.question_start}` : `Q${segment.question_start}–Q${segment.question_end}`;
  const numbers = associatedQuestions(segment);
  if (!numbers.length) return '未关联题号';
  const ranges = [];
  for (let index = 0; index < numbers.length; index++) {
    const start = numbers[index];
    while (index + 1 < numbers.length && numbers[index + 1] === numbers[index] + 1) index++;
    const end = numbers[index];
    ranges.push(start === end ? `Q${start}` : `Q${start}–Q${end}`);
  }
  return ranges.join(', ');
}
const preciseTime = (seconds) => { const millis = Math.round(seconds * 1000); return `${time(millis / 1000)}.${(millis % 1000).toString().padStart(3, '0')}`; };
const playbackStart = (segment) => segment.playback_start_time ?? Math.max(0, segment.start_time - (segment.lead_in_seconds ?? 1));
const jsonOptions = (method, body) => ({ method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });

function updateSegmentControls() {
  const ready = !!selected && Number.isFinite(audio.duration) && audio.duration > 0;
  const exam = selected?.material_type === 'cet4' || selected?.material_type === 'cet6';
  for (const id of ['add-segment', 'detect-segments', 'import-segments', 'full-audio']) $(id).disabled = !ready || segmentBusy;
  $('export-segments').disabled = !selected?.segments?.length || segmentBusy;
  $('open-edit-queue').disabled = !selected?.segments?.length || segmentBusy;
  $('open-muse').disabled = !ready;
  if (typeof museIsRunning === 'function' && museIsRunning()) $('open-muse').disabled = true;
  $('open-muse-import').disabled = !ready;
  $('group-materials').disabled = !ready || !exam || segmentBusy || !selected?.words?.length || !selected?.question_markers?.length;
  $('group-materials').title = exam ? '根据材料标题、题组提示和题号生成分段' : '四级、六级材料可按题型细分';
}
function renderSegments() {
  const segments = selected?.segments || [];
  $('segment-count').textContent = segments.length;
  $('segment-list').replaceChildren();
  if (!segments.length) {
    const empty = document.createElement('div'); empty.className = 'segment-empty';
    empty.innerHTML = '<i data-lucide="list-music"></i><h4>暂无分段</h4><p>当前材料没有分段记录</p>';
    $('segment-list').append(empty);
  }
  segments.forEach((segment, index) => {
    const row = document.createElement('div'); row.className = 'segment-row'; row.dataset.segmentId = segment.id;
    const play = document.createElement('button'); play.className = 'segment-play';
    play.innerHTML = '<strong></strong><span></span><small></small>';
    play.querySelector('strong').textContent = segment.title || `Seg ${index + 1}`;
    play.querySelector('span').textContent = questions(segment);
    play.querySelector('small').textContent = `${preciseTime(playbackStart(segment))} – ${preciseTime(segment.end_time)}`;
    play.title = `原始起点 ${preciseTime(segment.start_time)} · 前置 ${segment.lead_in_seconds ?? 1} 秒`;
    play.onclick = () => playSegment(segment); row.append(play);
    const download = document.createElement('a'); download.className = 'segment-download';
    download.href = `/api/audio-units/${selected.id}/segments/${segment.id}/audio`;
    download.download = `seg-${index + 1}.wav`; download.title = '导出分段音频'; download.setAttribute('aria-label', '导出分段音频');
    download.innerHTML = '<i data-lucide="download"></i>'; row.append(download);
    for (const [icon, label, handler] of [['pencil', '修改分段', () => openSegmentDialog(segment)], ['trash-2', '删除分段', () => deleteSegment(segment)]]) {
      const button = document.createElement('button'); button.className = 'icon-button'; button.title = label; button.setAttribute('aria-label', label);
      button.innerHTML = `<i data-lucide="${icon}"></i>`; button.disabled = segmentBusy; button.onclick = handler; row.append(button);
    }
    $('segment-list').append(row);
  });
  renderSegmentMarkers(); highlightSegments(); updateSegmentControls(); icons();
}
function renderSegmentMarkers() {
  $('segment-markers').replaceChildren();
  if (!Number.isFinite(audio.duration) || !audio.duration) return;
  (selected?.segments || []).forEach((segment, index) => {
    if (segment.start_time >= audio.duration) return;
    const marker = document.createElement('button'); marker.className = 'segment-marker';
    marker.style.left = `${playbackStart(segment) / audio.duration * 100}%`;
    marker.title = `${segment.title || `Seg ${index + 1}`} · ${questions(segment)}`; marker.setAttribute('aria-label', marker.title);
    marker.onclick = () => playSegment(segment); $('segment-markers').append(marker);
  });
}
function highlightSegments() {
  document.querySelectorAll('.segment-row').forEach((row) => {
    const segment = selected?.segments?.find((item) => item.id === row.dataset.segmentId);
    const inLeadIn = activeSegment && audio.currentTime >= playbackStart(activeSegment) && audio.currentTime < activeSegment.end_time;
    const current = inLeadIn ? activeSegment.id === segment?.id : !!segment && audio.currentTime >= segment.start_time && audio.currentTime < segment.end_time;
    row.classList.toggle('current', current);
    row.querySelector('.segment-play').setAttribute('aria-current', current ? 'true' : 'false');
  });
}
async function playSegment(segment) {
  if (!Number.isFinite(audio.duration) || segment.start_time >= audio.duration) { notice('分段起点超出可播放范围'); return; }
  activeSegment = segment; audio.currentTime = playbackStart(segment);
  try { await audio.play(); } catch { notice('无法播放此分段'); }
}
function clearSegmentPlayback() { activeSegment = null; }
function segmentTick() {
  if (activeSegment && audio.currentTime >= activeSegment.end_time) {
    const end = activeSegment.end_time; activeSegment = null; audio.pause(); audio.currentTime = Math.min(end, audio.duration);
  }
  highlightSegments();
}
function openSegmentDialog(segment = null) {
  editingUnit = selected?.id;
  editingSegment = segment?.id || null;
  $('segment-dialog-title').textContent = segment ? '修改分段' : '新增分段';
  $('segment-name').value = segment?.title || '';
  $('segment-kind').value = segment?.kind === 'material' && segment.part && segment.part !== 'whole' ? segment.part : segment?.kind || 'material';
  $('segment-lead-in').value = segment?.lead_in_seconds ?? 1;
  $('segment-start').value = segment?.start_time ?? Number(audio.currentTime.toFixed(3));
  $('segment-end').value = segment?.end_time ?? Number(audio.duration.toFixed(3));
  $('question-start').value = segment?.question_start ?? ''; $('question-end').value = segment?.question_end ?? '';
  const automatic = segment && segment.question_start == null && associatedQuestions(segment).length ? `自动关联：${questions(segment)}` : '';
  $('question-start').placeholder = automatic;
  $('question-end').placeholder = automatic;
  updateQuestionFields();
  $('segment-dialog').showModal();
}
async function segmentMutation(operation) {
  if (segmentBusy || !selected) return;
  const id = selected.id; segmentBusy = true; $('segment-status').textContent = '处理中…'; renderSegments();
  try {
    const result = await operation(id);
    if (selected?.id === id) { selected = result; clearSegmentPlayback(); renderSegments(); renderTranscript(); }
    return true;
  } catch (error) { notice(error.message); return false; }
  finally { segmentBusy = false; $('segment-status').textContent = ''; renderSegments(); }
}
async function deleteSegment(segment) {
  if (!confirm('删除这个分段？原始音频将保留。')) return;
  await segmentMutation((id) => api(`/${id}/segments/${segment.id}`, { method: 'DELETE' }));
}
function reviewSegments(document, unitId, materials = null) {
  if (!Array.isArray(document?.segments) || !document.segments.length || document.segments.length > 1000) throw new Error('分段 JSON 须包含 1–1000 个 segments');
  pendingSegments = { document, unitId };
  $('segment-review-summary').textContent = `${document.segments.length} 个分段 · ${document.question_markers?.length || 0} 个题号标记`;
  $('segment-replace-notice').textContent = materials ? `保存后将用 ${document.segments.length} 个正文、题前提示、单题及说明分段替换现有 ${selected.segments.length} 个分段。题号和转录保留；可取消预览。` : '保存后将替换当前材料的分段与题号标记。';
  $('segment-preview').replaceChildren();
  document.segments.forEach((segment, index) => {
    const row = window.document.createElement('p'); row.textContent = `${materials?.[index]?.title || segment.title || `Seg ${index + 1}`} · ${preciseTime(playbackStart(segment))}–${preciseTime(segment.end_time)} · ${questions(segment)}`;
    $('segment-preview').append(row);
  });
  $('segment-review-dialog').showModal();
}
$('add-segment').onclick = () => openSegmentDialog();
$('cancel-segment').onclick = () => $('segment-dialog').close();
function updateQuestionFields() {
  const type = $('segment-kind').value;
  const disabled = !['material', 'question'].includes(type);
  for (const id of ['question-start', 'question-end']) { $(id).disabled = disabled; if (disabled) $(id).value = ''; }
  $('question-start').required = type === 'question';
  if (type === 'question') { $('question-end').disabled = true; $('question-end').value = $('question-start').value; }
}
$('segment-kind').onchange = updateQuestionFields;
$('question-start').oninput = () => { if ($('segment-kind').value === 'question') $('question-end').value = $('question-start').value; };
$('segment-form').onsubmit = async (event) => {
  event.preventDefault();
  if (selected?.id !== editingUnit) { notice('材料已切换，请重新打开分段编辑'); return; }
  const start = $('segment-start').valueAsNumber, end = $('segment-end').valueAsNumber;
  const qStart = $('question-start').value === '' ? null : $('question-start').valueAsNumber;
  const type = $('segment-kind').value;
  const qEnd = type === 'question' ? qStart : $('question-end').value === '' ? null : $('question-end').valueAsNumber;
  if (end <= start || end > audio.duration + 0.001) { notice('终点须晚于起点且不超过音频时长'); return; }
  if ((qStart === null) !== (qEnd === null) || (qStart !== null && qEnd < qStart)) { notice('请填写完整且递增的题号范围'); return; }
  const part = ['body', 'prompt', 'question'].includes(type) ? type : 'whole';
  const body = { start_time: start, end_time: end, question_start: qStart, question_end: qEnd, title: $('segment-name').value.trim(), kind: part === 'whole' ? type : 'material', part, lead_in_seconds: $('segment-lead-in').valueAsNumber };
  $('save-segment').disabled = true;
  const saved = await segmentMutation((id) => api(`/${id}/segments${editingSegment ? `/${editingSegment}` : ''}`, jsonOptions(editingSegment ? 'PATCH' : 'POST', body)));
  $('save-segment').disabled = false; if (saved) $('segment-dialog').close();
};
$('detect-segments').onclick = async () => {
  if (segmentBusy || !selected) return;
  const id = selected.id; segmentBusy = true; $('segment-status').textContent = '正在检测静音…'; renderSegments();
  try { const result = await api(`/${id}/segments/detect`, { method: 'POST' }); if (selected?.id === id) reviewSegments(result, id); }
  catch (error) { notice(error.message); }
  finally { segmentBusy = false; $('segment-status').textContent = ''; renderSegments(); }
};
$('group-materials').onclick = async () => {
  if (segmentBusy || !selected) return;
  const id = selected.id; segmentBusy = true; $('segment-status').textContent = '正在划分正文、提示与问题…'; renderSegments();
  try {
    const result = await api(`/${id}/segments/materials`, { method: 'POST' });
    if (selected?.id === id) reviewSegments(result.document, id, result.materials);
  } catch (error) { notice(error.message); }
  finally { segmentBusy = false; $('segment-status').textContent = ''; renderSegments(); }
};
$('import-segments').onclick = () => $('segment-upload').click();
$('segment-upload').onchange = async (event) => {
  const file = event.target.files[0], id = selected?.id;
  try {
    if (!file || !id) return;
    if (file.size > 2 * 1024 * 1024) throw new Error('分段 JSON 须小于 2 MB');
    const document = JSON.parse(await file.text()); if (selected?.id === id) reviewSegments(document, id);
  } catch (error) { notice(error instanceof SyntaxError ? 'JSON 格式无效' : error.message); }
  finally { event.target.value = ''; }
};
$('cancel-review').onclick = () => { pendingSegments = null; $('segment-review-dialog').close(); };
$('segment-review-form').onsubmit = async (event) => {
  event.preventDefault();
  if (!pendingSegments || selected?.id !== pendingSegments.unitId) { notice('材料已切换，请重新导入'); return; }
  $('apply-segments').disabled = true;
  const saved = await segmentMutation((id) => api(`/${id}/segments`, jsonOptions('PUT', pendingSegments.document)));
  $('apply-segments').disabled = false; if (saved) { pendingSegments = null; $('segment-review-dialog').close(); }
};
$('export-segments').onclick = () => {
  const document = {
    segments: selected.segments.map(({ start_time, end_time, question_start, question_end, title, kind, lead_in_seconds, part }) => ({ start_time, end_time, question_start, question_end, title, kind, lead_in_seconds, part })),
    question_markers: selected.question_markers.map(({ question_number, time }) => ({ question_number, time })),
  };
  const url = URL.createObjectURL(new Blob([JSON.stringify(document, null, 2)], { type: 'application/json' }));
  const link = window.document.createElement('a'); link.href = url; link.download = 'helix-segments.json'; link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
};
$('full-audio').onclick = () => { clearSegmentPlayback(); audio.currentTime = 0; audio.play().catch(() => notice('无法播放此音频')); };
audio.addEventListener('timeupdate', segmentTick);
audio.addEventListener('loadedmetadata', () => { renderSegmentMarkers(); updateSegmentControls(); });
