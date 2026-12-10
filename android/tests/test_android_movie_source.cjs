/* Android must keep the PC v90 source-to-file default for the same verified manifest. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {test} = require('node:test');

const assets = path.join(__dirname, '../app/src/main/assets');
const pcFastSource = fs.readFileSync(path.join(assets, 'v90/fast-source-v74.js'), 'utf8');
const androidPort = fs.readFileSync(path.join(assets, 'v90-mobile/android-port.js'), 'utf8');

const pc = {document:{readyState:'loading', addEventListener() {}}, setInterval() {}};
pc.window = pc;
vm.runInNewContext(pcFastSource, pc);
const pcVideo = pc.window.bbxFastV74.biggestVideo;

const start = androidPort.indexOf('function pcFastVideoV90(');
assert(start >= 0, 'Android PC-selection mirror is present');
const end = androidPort.indexOf('\n  }', start);
assert(end >= 0, 'Android PC-selection mirror ends');
const androidVideo = vm.runInNewContext(`${androidPort.slice(start, end + 4)}\npcFastVideoV90`);

const fixtures = [
  ['largest video wins and ties keep source order', [
    {idx:0, name:'sample.mp4', len:80},
    {idx:1, name:'Feature.mkv', len:900},
    {idx:2, name:'Feature-copy.mp4', len:900},
    {idx:3, name:'trailer.webm', len:400},
    {idx:4, name:'release.nfo', len:9000},
    {idx:5, name:'captions.srt', len:12000},
    {idx:6, name:'audio.flac', len:40000},
  ]],
  ['desktop video extensions are retained', [
    {idx:0, name:'old.WMV', len:120},
    {idx:1, name:'feature.m2ts', len:700},
    {idx:2, name:'other.3gp', len:600},
  ]],
  ['audio-only and sidecar manifests have no PC video default', [
    {idx:0, name:'song.mp3', len:5000},
    {idx:1, name:'notes.txt', len:9000},
  ]],
];

test('Android keeps the PC v90 choice when a recognized video is present', () => {
  for (const [label, files] of fixtures.slice(0, 2)) {
    const manifest = {files};
    assert.equal(androidVideo(manifest)?.idx ?? null, pcVideo(manifest)?.idx ?? null, label);
  }
});

test('Android falls back to actual file candidates when names have no supported video suffix', () => {
  assert.equal(androidVideo({files:[{idx:3, name:'Feature', len:900}]})?.idx, 3, 'extensionless media');
  assert.equal(androidVideo({files:[{idx:4, name:'Feature.custom', len:900}]})?.idx, 4, 'unfamiliar extension');
  assert.equal(androidVideo({files:[{idx:5, name:'Feature.custom', len:1200}, {idx:6, name:'Feature.mp4', len:500}]})?.idx, 6,
    'keep the existing recognized-video preference when both are present');
});

test('Android falls back to audio when no named video is present', () => {
  const [, files] = fixtures[2];
  assert.equal(pcVideo({files}) ?? null, null, 'PC keeps its video-only default');
  assert.equal(androidVideo({files})?.idx, 0, 'Android can try the actual audio file');
});

test('Android uses the PC-selected file through the exact native selection endpoint', () => {
  assert.match(androidPort,
    /const selected = pcFastVideoV90\(manifest\);[\s\S]*?selectAndPlayFile\(manifest, selected\.idx, name, row \|\| null, true,/);
  assert.match(androidPort, /autoStartSingle: false/,
    'the original chooser must not race a duplicate single-file selection');
});
