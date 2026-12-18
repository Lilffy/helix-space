const assert = require('node:assert/strict');
const { chromium } = require(process.env.HELIX_PLAYWRIGHT || 'playwright');

const words = (text, start) => text.split(' ').map((word, index) => ({
  word, start: start + index * 0.2, end: start + index * 0.2 + 0.1,
}));

(async () => {
  const browser = await chromium.launch({ headless: true, channel: 'msedge' });
  const page = await browser.newPage({ viewport: { width: 1280, height: 900 } });
  const base = process.env.HELIX_URL || 'http://127.0.0.1:8765';
  const errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  let id;
  try {
    await page.goto(base);
    const wav = Buffer.alloc(44 + 8000 * 2 * 30);
    wav.write('RIFF'); wav.writeUInt32LE(wav.length - 8, 4); wav.write('WAVEfmt ', 8);
    wav.writeUInt32LE(16, 16); wav.writeUInt16LE(1, 20); wav.writeUInt16LE(1, 22);
    wav.writeUInt32LE(8000, 24); wav.writeUInt32LE(16000, 28);
    wav.writeUInt16LE(2, 32); wav.writeUInt16LE(16, 34);
    wav.write('data', 36); wav.writeUInt32LE(wav.length - 44, 40);
    await page.locator('#import-type').selectOption('cet6');
    const uploaded = page.waitForResponse((response) => response.url().endsWith('/api/audio-units') && response.request().method() === 'POST');
    await page.locator('#upload').setInputFiles({ name: 'cet6-mode-check.wav', mimeType: 'audio/wav', buffer: wav });
    id = (await (await uploaded).json()).id;
    await page.waitForFunction(() => document.getElementById('unit-title').textContent === 'cet6-mode-check'
      && !document.getElementById('play').disabled);
    const transcript = { words: [
      ...words('Recording one', 1),
      ...words('Questions one to two are based on the recording you have just heard', 6),
    ] };
    const report = { duration_seconds: 30, cuts: [
      { number: 1, marker_time: 10 }, { number: 2, marker_time: 15 },
    ] };
    const imported = await page.request.post(`${base}/api/audio-units/${id}/muse/import`, {
      data: { report, transcript },
    });
    assert.equal(imported.status(), 200);
    await page.reload();
    await page.waitForFunction(() => !document.getElementById('group-materials').disabled);
    await page.locator('#group-materials').click();
    await page.waitForFunction(() => document.getElementById('segment-review-dialog').open);
    assert.ok((await page.locator('#segment-preview').textContent()).includes('录音 1 · 正文'));
    await page.locator('#apply-segments').click();
    await page.waitForFunction(() => document.getElementById('segment-count').textContent === '5');
    assert.deepEqual(await page.locator('.segment-play span').allTextContents(),
      ['考试说明', '正文', '题前提示', 'Q1', 'Q2']);
    const changed = await page.request.patch(`${base}/api/audio-units/${id}`, {
      data: { material_type: 'talk' },
    });
    assert.equal(changed.status(), 200);
    await page.reload();
    await page.waitForFunction(() => document.getElementById('unit-meta').textContent.includes('演讲 / TED'));
    assert.ok(await page.locator('#group-materials').isDisabled());
    assert.ok(await page.locator('#detect-segments').isEnabled());
    assert.ok(await page.locator('#add-segment').isEnabled());
    assert.equal((await (await page.request.get(`${base}/api/audio-units/${id}`)).json()).segments.length, 5);
    assert.deepEqual(errors, []);
    console.log('CET-6 and TED browser modes passed');
  } finally {
    if (id) await page.request.delete(`${base}/api/audio-units/${id}`);
    await browser.close();
  }
})().catch((error) => { console.error(error); process.exitCode = 1; });
