let editUnitId = null, editDraft = [], editBusy = false, draggedEditId = null;

function editSegmentLabel(segment, index) {
  return segment.title || `Seg ${index + 1}`;
}

function renderEditQueue() {
  const segments = selected?.segments || [];
  const byId = new Map(segments.map((segment, index) => [segment.id, { segment, index }]));
  editDraft = editDraft.filter((id) => byId.has(id));
  const total = editDraft.reduce((sum, id) => {
    const { segment } = byId.get(id);
    return sum + segment.end_time - playbackStart(segment);
  }, 0);
  $('edit-queue-summary').textContent = `${editDraft.length} 段 · ${preciseTime(total)}`;
  $('edit-queue-list').replaceChildren();
  editDraft.forEach((id, position) => {
    const { segment, index } = byId.get(id);
    const row = document.createElement('div'); row.className = 'edit-queue-row'; row.draggable = !editBusy;
    row.dataset.segmentId = id;
    row.innerHTML = '<span class="edit-grip" title="拖拽排序"><i data-lucide="grip-vertical"></i></span><span class="edit-queue-copy"><strong></strong><small></small></span>';
    row.querySelector('strong').textContent = editSegmentLabel(segment, index);
    row.querySelector('small').textContent = `${questions(segment)} · ${preciseTime(playbackStart(segment))}–${preciseTime(segment.end_time)}`;
    for (const [icon, label, delta] of [['arrow-up', '上移', -1], ['arrow-down', '下移', 1]]) {
      const button = document.createElement('button'); button.className = 'icon-button'; button.type = 'button';
      button.title = label; button.setAttribute('aria-label', `${label} ${editSegmentLabel(segment, index)}`);
      button.innerHTML = `<i data-lucide="${icon}"></i>`;
      button.disabled = editBusy || position + delta < 0 || position + delta >= editDraft.length;
      button.onclick = () => {
        [editDraft[position], editDraft[position + delta]] = [editDraft[position + delta], editDraft[position]];
        renderEditQueue();
      };
      row.append(button);
    }
    const remove = document.createElement('button'); remove.className = 'icon-button'; remove.type = 'button';
    remove.title = '移出队列'; remove.setAttribute('aria-label', `移出 ${editSegmentLabel(segment, index)}`);
    remove.innerHTML = '<i data-lucide="x"></i>'; remove.disabled = editBusy;
    remove.onclick = () => { editDraft.splice(position, 1); renderEditQueue(); };
    row.append(remove);
    row.ondragstart = (event) => {
      draggedEditId = id; event.dataTransfer.effectAllowed = 'move';
      event.dataTransfer.setData('text/plain', id); row.classList.add('drag-source');
    };
    row.ondragend = () => { draggedEditId = null; row.classList.remove('drag-source'); };
    row.ondragover = (event) => { event.preventDefault(); event.dataTransfer.dropEffect = 'move'; row.classList.add('drag-target'); };
    row.ondragleave = () => row.classList.remove('drag-target');
    row.ondrop = (event) => {
      event.preventDefault(); event.stopPropagation(); row.classList.remove('drag-target');
      if (!draggedEditId || draggedEditId === id || !editDraft.includes(draggedEditId)) return;
      editDraft.splice(editDraft.indexOf(draggedEditId), 1);
      const after = event.clientY > row.getBoundingClientRect().top + row.offsetHeight / 2;
      editDraft.splice(editDraft.indexOf(id) + Number(after), 0, draggedEditId);
      renderEditQueue();
    };
    $('edit-queue-list').append(row);
  });
  const unused = segments.filter((segment) => !editDraft.includes(segment.id));
  $('edit-queue-available').hidden = !unused.length;
  $('edit-queue-unused').replaceChildren();
  unused.forEach((segment) => {
    const index = segments.indexOf(segment);
    const button = document.createElement('button'); button.type = 'button';
    button.innerHTML = '<i data-lucide="plus"></i><span></span>';
    button.querySelector('span').textContent = `${editSegmentLabel(segment, index)} · ${questions(segment)}`;
    button.title = '加入编辑队列'; button.disabled = editBusy || editDraft.length >= 200;
    button.onclick = () => { editDraft.push(segment.id); renderEditQueue(); };
    $('edit-queue-unused').append(button);
  });
  $('save-edit-queue').disabled = editBusy;
  $('export-edit-queue').disabled = editBusy || !editDraft.length || editDraft.length > 200 || total > 3600;
  $('edit-queue-reset').disabled = editBusy || segments.length > 200;
  icons();
}

async function persistEditQueue() {
  if (editBusy || selected?.id !== editUnitId) { notice('材料已切换，请重新打开音频编辑'); return false; }
  editBusy = true; $('edit-queue-status').textContent = '正在保存…'; renderEditQueue();
  try {
    const result = await api(`/${editUnitId}/segments/edit-queue`, jsonOptions('PUT', { segment_ids: editDraft }));
    if (selected?.id !== editUnitId) throw new Error('材料已切换');
    selected = result; $('edit-queue-status').textContent = '顺序已保存';
    return true;
  } catch (error) { $('edit-queue-status').textContent = ''; notice(error.message); return false; }
  finally { editBusy = false; renderEditQueue(); }
}

$('open-edit-queue').onclick = () => {
  if (!selected) return;
  editUnitId = selected.id;
  editDraft = [...selected.edit_queue];
  $('edit-queue-status').textContent = '';
  renderEditQueue(); $('edit-queue-dialog').showModal();
};
$('cancel-edit-queue').onclick = () => $('edit-queue-dialog').close();
$('edit-queue-reset').onclick = () => { editDraft = selected.segments.slice(0, 200).map((segment) => segment.id); renderEditQueue(); };
$('save-edit-queue').onclick = async () => { if (await persistEditQueue()) $('edit-queue-dialog').close(); };
$('export-edit-queue').onclick = async () => {
  if (!editDraft.length || !await persistEditQueue()) return;
  const link = document.createElement('a');
  link.href = `/api/audio-units/${editUnitId}/segments/edit-queue/audio`;
  link.download = 'helix-edit.wav';
  link.click();
  $('edit-queue-status').textContent = '正在拼接，完成后将开始下载';
};
