const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.HELIX_PLAYWRIGHT || 'playwright');

(async () => {
  const browser = await chromium.launch({ headless: true, channel: 'msedge' });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  const base = 'http://127.0.0.1:8765';
  let id;
  try {
    await page.goto(base);
    const uploaded = page.waitForResponse((response) => response.url().endsWith('/api/audio-units') && response.request().method() === 'POST');
    await page.locator('#upload').setInputFiles(path.resolve('test-results/muse-smoke.wav'));
    id = (await (await uploaded).json()).id;
    await page.waitForFunction(() => document.getElementById('unit-title').textContent === 'muse-smoke' && !document.getElementById('play').disabled);
    await page.locator('#add-segment').click();
    await page.locator('#segment-start').fill('0');
    await page.locator('#save-segment').click();
    await page.waitForFunction(() => !document.getElementById('segment-dialog').open);
    await page.locator('#open-muse').click();
    await page.locator('#muse-model').selectOption('tiny.en');
    await page.locator('#muse-expected').fill('2');
    await page.locator('#start-muse').click();
    await page.waitForFunction(() => !document.getElementById('muse-dialog').open);
    await page.waitForFunction(() => !document.getElementById('muse-result').hidden, null, { timeout: 180000 }).catch(async () => {
      throw new Error(`Muse did not finish: ${await page.locator('#muse-state').textContent()}`);
    });
    const jobs = await (await page.request.get(`${base}/api/audio-units/${id}/muse/jobs`)).json();
    const job = jobs[0];
    if (job.status === 'failed') console.log(await (await page.request.get(`${base}/api/audio-units/${id}/muse/jobs/${job.id}/files/run.log`)).text());
    assert.ok(['succeeded', 'partial'].includes(job.status), JSON.stringify(job));
    assert.equal(job.result.cuts.length, 2);
    console.log(`Real Muse ${job.status}: ${job.result.cuts.length} questions, ${job.result.word_count} words`);
    await page.locator('#muse-result').click();
    await page.screenshot({ path: path.resolve('test-results/muse-results.png'), fullPage: true });
    const downloadEvent = page.waitForEvent('download');
    await page.locator('#muse-cuts a').first().click();
    const download = await downloadEvent;
    assert.equal(await download.failure(), null);
    await page.locator('#apply-muse').click();
    await page.waitForFunction(() => !document.getElementById('muse-result-dialog').open);
    assert.equal(await page.locator('#segment-count').textContent(), '1');
    assert.equal(await page.locator('.segment-play span').first().textContent(), 'Q1–Q2');
    assert.ok((await page.locator('.segment-marker').first().getAttribute('aria-label')).includes('Q1–Q2'));
    assert.ok((await page.locator('#transcript-content').textContent()).includes('library'));
    const unit = await (await page.request.get(`${base}/api/audio-units/${id}`)).json();
    assert.equal(unit.question_markers.length, 2);
    assert.equal(unit.segments.length, 1);
    assert.equal(unit.segments[0].question_start, null);
    assert.ok(unit.question_markers.every((marker) => marker.segment_id === unit.segments[0].id));
    assert.equal(await page.locator('#question-marker-summary').textContent(), '题号标记 · 2');
    const report = await (await page.request.get(`${base}/api/audio-units/${id}/muse/jobs/${job.id}/files/slice_report.json`)).json();
    const transcript = await (await page.request.get(`${base}/api/audio-units/${id}/muse/jobs/${job.id}/files/transcript_words.json`)).json();
    await page.locator('#open-muse-import').click();
    await page.locator('#muse-report-file').setInputFiles({ name: 'slice_report.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(report)) });
    await page.locator('#muse-transcript-file').setInputFiles({ name: 'transcript_words.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(transcript)) });
    await page.locator('#muse-import-form button[type=submit]').click();
    await page.waitForFunction(() => !document.getElementById('muse-import-dialog').open);
    assert.equal(await page.locator('#segment-count').textContent(), '1');
    await page.screenshot({ path: path.resolve('test-results/muse-desktop.png'), fullPage: true });
    await page.reload();
    await page.waitForFunction(() => document.getElementById('transcript-status').textContent !== '未转录');
    assert.equal(await page.locator('.segment-play span').first().textContent(), 'Q1–Q2');
    assert.ok(await page.locator('#muse-result').isVisible());
    for (const width of [390, 320]) {
      await page.setViewportSize({ width, height: 844 });
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
      await page.screenshot({ path: path.resolve(`test-results/muse-${width}.png`), fullPage: true });
    }
    assert.deepEqual(errors, []);
    console.log('Real Muse browser workflow passed: analysis, question clips, import, preserved material grouping, transcript, reload, mobile.');
  } finally {
    if (id) {
      const response = await page.request.delete(`${base}/api/audio-units/${id}`);
      console.log(`Test material cleanup: ${response.status()}`);
    }
    await browser.close();
  }
})().catch((error) => { console.error(error); process.exitCode = 1; });
