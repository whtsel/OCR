const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../app/src/main');
const java = (name) => fs.readFileSync(path.join(root, 'java/com/blackboxstream/mobile', name), 'utf8');
const player = java('PlayerActivity.java');
const transfer = java('TorrentTransfer.java');
const network = java('TorrentNetwork.java');
const webSeed = java('TorrentWebSeed.java');
const meta = java('TorrentMeta.java');
const gradle = fs.readFileSync(path.resolve(__dirname, '../app/build.gradle'), 'utf8');
const smoke = fs.readFileSync(path.resolve(__dirname, '../app/src/androidTest/java/com/blackboxstream/mobile/BlackBoxSmoke.java'), 'utf8');

 test('torrent movies use LibVLC with progressive loopback ranges and embedded subtitle support', () => {
  assert.match(gradle, /org\.videolan\.android:libvlc-all:3\.6\.5/);
  assert.match(player, /new LibVLC\(/);
  assert.match(player, /TorrentStreamServer\.start\(/);
  assert.match(player, /candidate\.attachViews\(vlcLayout, null, true, false\)/,
    'VLCVideoLayout must be attached through LibVLC’s layout-aware API');
  assert.match(player, /:sub-autodetect-file/);
  assert.match(player, /:network-caching=/);
  assert.doesNotMatch(player, /WebView|movieResponse|movie-player\.html/,
    'the torrent movie path must not quietly fall back to HTML5 as its default');
});

test('torrent data is exposed on arrival without piece-hash gates in either transport path', () => {
  assert.match(transfer, /private final BitSet available/);
  assert.match(transfer, /No SHA-1 comparison here/);
  assert.match(transfer, /while \(!closed && !abandoned && !available\.get\(piece\)\)/,
    'the reader waits for bytes, not for an integrity-verification result');
  for (const source of [network, webSeed]) {
    assert.doesNotMatch(source, /checksPiece\s*\(/,
      'peer and web-seed data must not pass through a retained per-piece hash check');
  }
  assert.match(meta, /pieceCount/);
  assert.doesNotMatch(meta, /final byte\[\] info, hash, hashes/,
    'the experimental parser does not retain per-piece hash data for hidden validation');
});

test('device and host checks exercise the unverified stream path explicitly', () => {
  assert.match(smoke, /LibVLC streams torrent bytes before the offline copy is complete/);
  assert.match(smoke, /LibVLC reopens the completed movie/);
  const host = fs.readFileSync(path.join(__dirname, 'HostChecks.java'), 'utf8');
  assert.match(host, /torrent reader exposes received bytes even when their SHA-1 is wrong/);
  assert.match(host, /accepts corrupt web-seed pieces instead of verifying content hashes/);
  assert.match(host, /LibVLC loopback bridge serves an exact HTTP byte range/);
});
