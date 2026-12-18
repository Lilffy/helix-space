let museTimer, museVersion = 0, currentMuseJob = null, museDialogUnit = null, resultMuseJob = null;
let highlightedWord = -1, transcribingUnit = null, transcriptFrame = null, transcriptButtons = [];
function endsTranscriptSentence(value) {
  if (/^(?:Mr|Mrs|Ms|Dr|Prof|St|vs|etc|U\.S|U\.K)\.$/i.test(value)) return false;
  return /[.!?。！？]["'”’)]*$/.test(value);
}
function needsTranscriptSpace(previous, current) {
  if (!previous) return false;
  return !/^[,.;:!?%)}\]、。！？]/.test(current)
    && !/^['’](?:s|d|ll|re|ve|m|t)\b/i.test(current)
    && !/[([{£$€#–—-]$/.test(previous)
    && !/^[-–—]/.test(current);
}
function museIsRunning() { return currentMuseJob?.audio_unit_id === selected?.id && ['queued', 'running'].includes(currentMuseJob?.status); }
function highlightTranscriptWord() {
  const words = selected?.words || [];
  let low = 0, high = words.length;
  while (low < high) {
    const middle = (low + high) >> 1;
    if (words[middle].start <= audio.currentTime) low = middle + 1;
    else high = middle;
  }
  const candidate = low - 1;
  const current = candidate >= 0 && audio.currentTime < words[candidate].end ? candidate : -1;
  if (current === highlightedWord) return;
  if (highlightedWord >= 0) transcriptButtons[highlightedWord]?.classList.remove('active');
  highlightedWord = current;
  if (current >= 0) {
    transcriptButtons[current]?.classList.add('active');
    const word = transcriptButtons[current], container = $('transcript-content');
    if (!audio.paused && (word.offsetTop < container.scrollTop || word.offsetTop + word.offsetHeight > container.scrollTop + container.clientHeight)) {
      container.scrollTop = Math.max(0, word.offsetTop - container.clientHeight / 2);
    }
  }
}
function renderTranscript() {
  const markers = selected?.question_markers || [];
  $('question-marker-summary').textContent = `题号标记 · ${markers.length}`;
  $('question-marker-list').replaceChildren();
  for (const marker of markers) {
    const button = document.createElement('button'); button.textContent = `Q${marker.question_number} · ${preciseTime(marker.time)}`;
    button.onclick = () => { clearSegmentPlayback(); audio.currentTime = marker.time; audio.play().catch(() => notice('无法播放此音频')); };
    $('question-marker-list').append(button);
  }
  const words = selected?.words || [];
  highlightedWord = -1; transcriptButtons = [];
  $('transcript-status').textContent = words.length ? `${words.length} 词` : '未转录';
  $('transcribe').hidden = !selected || !!words.length;
  $('transcribe').disabled = !!transcribingUnit;
  $('transcript-content').className = words.length ? 'transcript-text' : 'transcript-empty';
  if (words.length) {
    const fragment = document.createDocumentFragment();
    let line = null, lineWords = 0;
    words.forEach((word, index) => {
      const value = word.word.trim();
      const previous = words[index - 1];
      const previousValue = previous?.word.trim() || '';
      const pause = previous && word.start - previous.end >= 2;
      if (!line || endsTranscriptSentence(previousValue) || (pause && lineWords >= 5) || lineWords >= 55) {
        line = document.createElement('p'); line.className = 'transcript-sentence';
        fragment.append(line); lineWords = 0;
      }
      const button = document.createElement('button');
      button.className = 'transcript-word';
      button.textContent = value;
      button.title = `${value} · ${preciseTime(word.start)}`;
      button.onclick = () => {
        clearSegmentPlayback(); audio.currentTime = word.start;
        audio.play().catch(() => notice('无法播放此音频'));
        highlightTranscriptWord();
      };
      if (lineWords && needsTranscriptSpace(previousValue, value)) line.append(document.createTextNode(' '));
      line.append(button); transcriptButtons.push(button); lineWords++;
    });
    $('transcript-content').replaceChildren(fragment);
    highlightTranscriptWord();
  }
  else $('transcript-content').innerHTML = '<span class="empty-icon"><i data-lucide="text-select"></i></span><h4>暂无转录文本</h4><p>这段材料还没有转录记录</p>';
  icons();
}
audio.addEventListener('timeupdate', highlightTranscriptWord);
audio.addEventListener('seeked', highlightTranscriptWord);
audio.addEventListener('play', () => {
  const follow = () => {
    highlightTranscriptWord();
    if (!audio.paused) transcriptFrame = requestAnimationFrame(follow);
  };
  if (transcriptFrame === null) transcriptFrame = requestAnimationFrame(follow);
});
audio.addEventListener('pause', () => {
  if (transcriptFrame !== null) cancelAnimationFrame(transcriptFrame);
  transcriptFrame = null;
  highlightTranscriptWord();
});
$('transcribe').onclick = async () => {
  if (!selected || transcribingUnit) return;
  if (!await requireModel('tiny.en')) return;
  const unitId = selected.id;
  transcribingUnit = unitId; $('transcribe').disabled = true; $('transcript-status').textContent = '转录中…';
  try {
    const result = await api(`/${unitId}/transcript/transcribe`, { method: 'POST' });
    if (selected?.id === unitId) { selected = result; renderTranscript(); }
  } catch (error) {
    if (selected?.id === unitId) { renderTranscript(); notice(error.message); }
  } finally {
    transcribingUnit = null;
    if (selected?.id === unitId) $('transcribe').disabled = false;
  }
};
async function refreshMuse() {
  clearTimeout(museTimer); const version = ++museVersion, unitId = selected?.id;
  currentMuseJob = null; $('muse-result').hidden = true; $('muse-state').textContent = '';
  if (!unitId) return;
  async function poll() {
    try {
      const jobs = await api(`/${unitId}/muse/jobs`);
      if (version !== museVersion || selected?.id !== unitId) return;
      currentMuseJob = jobs[0] || null;
      if (!currentMuseJob) return;
      const status = currentMuseJob.status;
      $('muse-state').textContent = { queued: 'Muse 等待中', running: 'Muse 分析中…', succeeded: 'Muse 分析完成', partial: 'Muse 分析完成，有漏识别题号', failed: `Muse 失败：${currentMuseJob.error}` }[status];
      const progress = currentMuseJob.progress;
      if (progress && status === 'running') {
        const stage = { initializing: '准备中', downloading: '下载模型', loading: '加载模型', transcribing: '转录中', detecting: '定位题号', exporting: '导出切片' }[progress.stage] || '处理中';
        $('muse-state').textContent = `${stage} · 已用 ${time(progress.elapsed_seconds)}${progress.device ? ` · ${progress.device === 'cuda' ? 'GPU' : 'CPU'}` : ''}`;
      }
      $('muse-result').hidden = !['succeeded', 'partial', 'failed'].includes(status);
      $('open-muse').disabled = ['queued', 'running'].includes(status);
      if (['queued', 'running'].includes(status)) museTimer = setTimeout(poll, 2000);
    } catch (error) { if (version === museVersion) $('muse-state').textContent = error.message; }
  }
  await poll();
}
$('open-muse').onclick = async () => { if (!await requireModel($('muse-model').value)) return; museDialogUnit = selected.id; $('muse-dialog').showModal(); };
$('cancel-muse').onclick = () => $('muse-dialog').close();
$('muse-form').onsubmit = async (event) => {
  event.preventDefault(); if (selected?.id !== museDialogUnit) { notice('材料已切换'); return; }
  if (!await requireModel($('muse-model').value)) return;
  $('start-muse').disabled = true;
  try {
    await api(`/${museDialogUnit}/muse/jobs`, jsonOptions('POST', { model: $('muse-model').value, expected: $('muse-expected').valueAsNumber, device: $('muse-device').value, beam_size: Number($('muse-beam').value) }));
    $('muse-dialog').close(); await refreshMuse();
  } catch (error) { notice(error.message); }
  finally { $('start-muse').disabled = false; }
};
function museLink(filename, label) {
  const link = document.createElement('a');
  link.href = `/api/audio-units/${resultMuseJob.audio_unit_id}/muse/jobs/${resultMuseJob.id}/files/${encodeURIComponent(filename)}`;
  link.download = filename; link.textContent = label; return link;
}
$('muse-result').onclick = () => {
  resultMuseJob = currentMuseJob; if (!resultMuseJob) return;
  const result = resultMuseJob.result;
  $('muse-cuts').replaceChildren(); $('muse-downloads').replaceChildren();
  $('muse-summary').textContent = result ? `定位 ${result.cuts.length}/${result.expected_questions} 题 · ${result.word_count} 词${result.missing_questions.length ? ` · 缺失题号：${result.missing_questions.join(', ')}` : ''}` : resultMuseJob.error;
  $('apply-muse').hidden = !result;
  for (const cut of result?.cuts || []) {
    const row = document.createElement('div'); row.className = 'muse-cut';
    const text = document.createElement('span'); text.textContent = `Q${cut.number} · ${preciseTime(cut.marker_time)}`;
    row.append(text, museLink(`question_${String(cut.number).padStart(2, '0')}.wav`, '下载切片')); $('muse-cuts').append(row);
  }
  for (const filename of result ? ['slice_report.json', 'transcript_words.json', 'run.log'] : ['run.log']) $('muse-downloads').append(museLink(filename, filename));
  $('muse-result-dialog').showModal();
};
$('close-muse-result').onclick = () => $('muse-result-dialog').close();
$('muse-result-form').onsubmit = async (event) => {
  event.preventDefault(); if (selected?.id !== resultMuseJob?.audio_unit_id) { notice('材料已切换'); return; }
  $('apply-muse').disabled = true;
  const job = resultMuseJob;
  const saved = await segmentMutation((id) => api(`/${id}/muse/jobs/${job.id}/apply`, { method: 'POST' }));
  $('apply-muse').disabled = false; if (saved) $('muse-result-dialog').close();
};
$('open-muse-import').onclick = () => { museDialogUnit = selected.id; $('muse-import-form').reset(); $('muse-import-dialog').showModal(); };
$('cancel-muse-import').onclick = () => $('muse-import-dialog').close();
$('muse-import-form').onsubmit = async (event) => {
  event.preventDefault(); const id = museDialogUnit;
  try {
    const reportFile = $('muse-report-file').files[0], transcriptFile = $('muse-transcript-file').files[0];
    if (reportFile.size > 20 * 1024 * 1024 || transcriptFile.size > 20 * 1024 * 1024) throw new Error('单份 JSON 须小于 20 MB');
    const report = JSON.parse(await reportFile.text()), transcript = JSON.parse(await transcriptFile.text());
    if (selected?.id !== id) throw new Error('材料已切换');
    const saved = await segmentMutation((unitId) => api(`/${unitId}/muse/import`, jsonOptions('POST', { report, transcript })));
    if (saved) $('muse-import-dialog').close();
  } catch (error) { notice(error instanceof SyntaxError ? 'JSON 格式无效' : error.message); }
};
