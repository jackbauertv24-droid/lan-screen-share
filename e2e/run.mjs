// Installs the debug app on a running emulator and watches it from a real Chromium.
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import assert from 'node:assert/strict';
import { chromium } from 'playwright';

const PKG = 'app.lanscreenshare';
const OUT = new URL('./out/', import.meta.url).pathname;
fs.mkdirSync(OUT, { recursive: true });

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const adb = (...args) => execFileSync('adb', args, { encoding: 'utf8', maxBuffer: 1 << 26, timeout: 60000 });
const sh = (command) => adb('shell', command);
const step = (text) => console.log(`${new Date().toISOString().slice(11, 19)} ${text}`);

async function until(what, probe, timeout = 60000) {
  const end = Date.now() + timeout;
  let last;
  while (Date.now() < end) {
    try {
      const value = await probe();
      if (value) return value;
    } catch (error) { last = error; }
    await sleep(500);
  }
  throw new Error(`timed out waiting for ${what}${last ? `: ${last.message}` : ''}`);
}

function nodes() {
  sh('uiautomator dump /sdcard/ui.xml');
  const xml = sh('cat /sdcard/ui.xml');
  return [...xml.matchAll(/ text="([^"]*)"[^>]*? bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/g)]
    .map(([, text, x1, y1, x2, y2]) => ({ text, x: (+x1 + +x2) >> 1, y: (+y1 + +y2) >> 1 }));
}
const onPhone = (what, match) => until(`"${what}" on the phone`, () => nodes().find((n) => match(n.text)));
async function tap(text) {
  const node = await onPhone(text, (t) => t === text);
  sh(`input tap ${node.x} ${node.y}`);
}
async function rotate(quarter) {
  // The subcommand was renamed after Android 10.
  sh(`wm user-rotation lock ${quarter} || wm set-user-rotation lock ${quarter} || true`);
  sh(`settings put system accelerometer_rotation 0; settings put system user_rotation ${quarter}`);
  await until(`phone rotation ${quarter}`, () => {
    sh('screencap -p /sdcard/r.png');
    const header = Buffer.from(sh('head -c 24 /sdcard/r.png | base64').trim(), 'base64');
    return (header.readUInt32BE(16) > header.readUInt32BE(20)) === (quarter === 1);
  }, 20000);
}
const frames = (page) => page.evaluate(() => document.getElementById('video').getVideoPlaybackQuality().totalVideoFrames);
// A small copy of the picture, to tell new content from a repeated frame.
const picture = (page) => page.evaluate(() => {
  const canvas = document.createElement('canvas');
  canvas.width = canvas.height = 32;
  const context = canvas.getContext('2d');
  context.drawImage(video, 0, 0, 32, 32);
  return [...context.getImageData(0, 0, 32, 32).data];
});
const difference = (a, b) => a.reduce((sum, value, i) => sum + Math.abs(value - b[i]), 0) / a.length;
const state = (page) => page.evaluate(() => document.body.dataset.state);
const message = (page) => page.textContent('#message');

let browser;
let page;
try {
  adb('install', '-r', '-g', 'app/build/outputs/apk/debug/app-debug.apk');
  // Pre-grants the system capture dialog, which differs between Android versions.
  sh(`appops set ${PKG} PROJECT_MEDIA allow`);
  await rotate(0);
  adb('logcat', '-c');
  sh(`am start -W -n ${PKG}/.MainActivity`);

  step('start sharing');
  await tap('Start sharing');
  const link = (await onPhone('link', (t) => /^http:\/\/.+#[A-Z2-9]{8}$/.test(t))).text;
  const [, port, code] = link.match(/:(\d+)\/#(.+)$/);
  adb('forward', `tcp:${port}`, `tcp:${port}`);
  const base = `http://127.0.0.1:${port}/`;

  // The emulator can reach this machine but not the reverse, so the browser must reveal its
  // real address instead of an mDNS name for the direct connection to form.
  browser = await chromium.launch({ args: ['--disable-features=WebRtcHideLocalIpsWithMdns'] });
  page = await browser.newPage();
  page.on('console', (m) => console.log(`  [browser ${m.type()}] ${m.text()}`));
  page.on('pageerror', (e) => console.log(`  [browser error] ${e.message}`));

  step('a wrong code is refused');
  await page.goto(`${base}#WRONGXYZ`);
  await until('refusal', async () => (await message(page)).includes('not correct'));

  step('the right code waits for the phone');
  await page.goto('about:blank');
  await page.goto(`${base}#${code}`);
  const pin = await until('pin', () => page.textContent('#pin'));
  await onPhone(`pin ${pin}`, (t) => t === pin);
  assert.equal(await state(page), 'waiting');
  assert.equal(await page.evaluate(() => document.getElementById('video').srcObject), null);

  assert.ok(sh('dumpsys media_projection').includes(PKG), 'capture is visible to dumpsys');

  step('approve, then video plays');
  await tap('Allow');
  await until('video', async () => (await state(page)) === 'playing');
  const portrait = await page.evaluate(() => [video.videoWidth, video.videoHeight]);
  assert.ok(portrait[1] > portrait[0], `portrait video, got ${portrait}`);
  await page.screenshot({ path: `${OUT}portrait.png` });
  const colours = await page.evaluate(() => {
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = 64;
    const context = canvas.getContext('2d');
    context.drawImage(video, 0, 0, 64, 64);
    return new Set(new Uint32Array(context.getImageData(0, 0, 64, 64).data.buffer)).size;
  });
  assert.ok(colours > 10, `picture has content, got ${colours} colours`);

  step('still connected after 40 quiet seconds');
  const quiet = await frames(page);
  await sleep(40000);
  assert.equal(await state(page), 'playing');
  const repeated = await frames(page) - quiet;
  assert.ok(repeated >= 20, `a static screen must keep sending frames, got ${repeated} in 40 s`);

  step('rotation is followed');
  await rotate(1);
  await until('landscape video', () => page.evaluate(() => video.videoWidth > video.videoHeight));
  await page.screenshot({ path: `${OUT}landscape.png` });
  await rotate(0);
  await until('portrait video', () => page.evaluate(() => video.videoWidth < video.videoHeight));

  step('sharing continues with the app in the background');
  const before = await picture(page);
  sh('input keyevent KEYCODE_HOME');
  await until('the home screen in the video', async () => difference(before, await picture(page)) > 5);
  sh(`am start -W -n ${PKG}/.MainActivity`);

  step('the phone can remove a viewer');
  await tap('Disconnect');
  await until('removal', async () => (await message(page)).includes('disconnected this viewer'));
  assert.equal(await page.evaluate(() => video.srcObject), null);

  const reconnect = async () => {
    await page.click('#connect');
    await until('another request', () => page.textContent('#pin'));
    await tap('Allow');
    await until('video again', async () => (await state(page)) === 'playing');
  };
  step('reconnecting always brings the picture back');
  for (let round = 0; round < 3; round++) {
    await reconnect();
    await tap('Disconnect');
    await until('removal', async () => (await message(page)).includes('disconnected this viewer'));
  }

  step('stopping closes everything');
  await reconnect();
  await tap('Stop sharing');
  await until('goodbye', async () => (await message(page)).includes('stopped sharing'));
  await onPhone('idle screen', (t) => t === 'Start sharing');
  await sleep(3000);
  const left = sh('dumpsys notification --noredact').split('\n')
    .filter((line) => line.includes('NotificationRecord(') && line.includes(`pkg=${PKG}`));
  assert.deepEqual(left, [], 'no notification may outlive the session');
  await assert.rejects(fetch(base), 'port must be closed');
  assert.ok(!sh('dumpsys media_projection').includes(PKG), 'Android must report that capture ended');

  step('sharing can start again');
  await tap('Start sharing');
  const second = (await onPhone('new link', (t) => /#[A-Z2-9]{8}$/.test(t))).text;
  assert.notEqual(second.split('#')[1], code, 'each session has a new code');

  const crashes = adb('logcat', '-d').split('\n').filter((l) => /FATAL EXCEPTION|Fatal signal/.test(l));
  assert.deepEqual(crashes, []);
  step('all good');
} catch (error) {
  console.error(error);
  if (page) await page.screenshot({ path: `${OUT}failure-browser.png` }).catch(() => {});
  process.exitCode = 1;
} finally {
  try {
    fs.writeFileSync(`${OUT}logcat.txt`, adb('logcat', '-d'));
    sh('screencap -p /sdcard/s.png');
    adb('pull', '/sdcard/s.png', `${OUT}phone.png`);
  } catch (error) { console.error(error.message); }
  if (browser) await browser.close();
}
