let modelState = { import_only: false, models: [] };

async function refreshModels() {
  const response = await fetch('/api/models');
  if (!response.ok) throw new Error('无法读取模型状态');
  modelState = await response.json();
  const installed = modelState.models.filter((item) => item.installed);
  $('model-badge').textContent = modelState.import_only && !installed.length ? '导入语音模型' : '语音模型';
  $('open-models').classList.toggle('needs-model', modelState.import_only && !installed.length);
  $('model-help').textContent = modelState.import_only
    ? '播放和手动分段无需模型；转录及 Muse 识别需要导入模型 ZIP。模型仅保存在这台电脑上。'
    : '可导入模型 ZIP，供转录和 Muse 识别离线使用。';
  $('muse-form').querySelector('p').textContent = modelState.import_only
    ? '适用于顺序播报题号的材料。所选模型须先从 ZIP 导入。'
    : '适用于顺序播报题号的材料。无题号的音频可直接转录。首次使用所选模型可能需要下载。';
  $('model-list').replaceChildren();
  for (const item of modelState.models) {
    const row = document.createElement('div'); row.className = 'model-row';
    const name = document.createElement('strong'); name.textContent = item.id;
    const status = document.createElement('span'); status.textContent = item.installed ? '已导入' : '未导入';
    row.append(name, status); $('model-list').append(row);
    const option = [...$('muse-model').options].find((entry) => entry.value === item.id);
    if (option) option.textContent = `${item.id}${item.installed ? ' · 已导入' : item.id === 'tiny.en' ? ' · 快速' : ''}`;
  }
  return modelState;
}

async function requireModel(name) {
  try {
    const state = await refreshModels();
    if (!state.import_only || state.models.some((item) => item.id === name && item.installed)) return true;
    $('model-import-status').textContent = `请先导入 ${name} 模型 ZIP`;
    $('model-dialog').showModal();
    return false;
  } catch (error) { notice(error.message); return false; }
}

$('open-models').onclick = async () => {
  try { await refreshModels(); $('model-dialog').showModal(); }
  catch (error) { notice(error.message); }
};
$('cancel-model').onclick = () => $('model-dialog').close();
$('model-form').onsubmit = async (event) => {
  event.preventDefault();
  const file = $('model-file').files[0];
  if (!file) return;
  if (file.size > 1024 * 1024 * 1024) { $('model-import-status').textContent = '模型 ZIP 超过 1 GB'; return; }
  const form = new FormData(); form.append('file', file);
  $('install-model').disabled = true;
  $('model-import-status').textContent = '正在导入并校验模型…';
  try {
    const response = await fetch('/api/models/import', { method: 'POST', body: form });
    const result = await response.json();
    if (!response.ok) throw new Error(typeof result.detail === 'string' ? result.detail : '模型导入失败');
    $('model-import-status').textContent = `${result.model} 已导入，可以离线转录。`;
    $('model-file').value = '';
    await refreshModels();
  } catch (error) { $('model-import-status').textContent = error.message; }
  finally { $('install-model').disabled = false; }
};
document.addEventListener('DOMContentLoaded', () => refreshModels().catch((error) => notice(error.message)));
