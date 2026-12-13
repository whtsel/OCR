const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../app/src/main');
const java = (name) => fs.readFileSync(path.join(root, 'java/com/blackboxstream/mobile', name), 'utf8');
const player = java('PlayerActivity.java');
const jobs = java('TorrentJobs.java');
const service = java('PlaybackService.java');
const transfer = java('TorrentTransfer.java');
const network = java('TorrentNetwork.java');
const webSeed = java('TorrentWebSeed.java');
const meta = java('TorrentMeta.java');
const streamServer = java('TorrentStreamServer.java');
const gradle = fs.readFileSync(path.resolve(__dirname, '../app/build.gradle'), 'utf8');
const standaloneBuild = fs.readFileSync(path.resolve(__dirname, '../tools/build_apk.sh'), 'utf8');
const smoke = fs.readFileSync(path.resolve(__dirname, '../app/src/androidTest/java/com/blackboxstream/mobile/BlackBoxSmoke.java'), 'utf8');

 test('torrent movies use LibVLC with progressive loopback ranges and embedded subtitle support', () => {
  assert.match(gradle, /org\.videolan\.android:libvlc-all:3\.6\.5/);
  assert.match(player, /new LibVLC\(/);
  assert.match(player, /TorrentStreamServer\.start\(/);
  assert.match(player, /candidate\.attachViews\(vlcLayout, null, true, false\)/,
    'VLCVideoLayout must be attached through LibVLC’s layout-aware API');
  assert.match(player, /vlcLayout\.setVisibility\(View\.VISIBLE\);[\s\S]{0,320}candidate\.attachViews/,
    'the VLC surface must be visible before LibVLC attaches and starts its media');
  assert.match(player, /vlcLayout\.setVisibility\(opened \? View\.VISIBLE : View\.GONE\)/,
    'do not hide the video surface while playback is opening or buffering');
  assert.match(player, /:sub-autodetect-file/);
  assert.match(player, /:network-caching=/);
  assert.match(player, /stage\.setKeepScreenOn\(opened && !vlcCompleted && \(playingNow \|\| !vlcStarted\)\)/,
    'the foreground screen must stay awake during LibVLC buffering as well as playback');
  assert.match(player, /candidate\.play\(\);\s*refreshVlcUi\(\);/);
  assert.doesNotMatch(player, /WebView|movieResponse|movie-player\.html/,
    'the torrent movie path must not quietly fall back to HTML5 as its default');
});

test('standalone transport APK resolves LibVLC without enabling the Music helper', () => {
  assert.match(standaloneBuild, /:app:assembleDebug -PbbxMusicHelper=false/);
  assert.match(standaloneBuild, /tools\/pack_apk\.py" --check/);
});

test('LibVLC starts as soon as the torrent is queued and waits for its live reader', () => {
  assert.match(player, /entry\.transfer >= 0 \|\| store\.isOffline\(entry\)/,
    'do not delay LibVLC setup until after the transfer worker has received its first piece');
  assert.match(player, /TorrentJobs\.open\(store, current\)/);
  assert.match(service, /TorrentJobs\.open\(store, next\)/,
    'the Android fallback uses the same wait-for-reader behavior as LibVLC');
  assert.match(jobs, /long deadline = System\.nanoTime\(\) \+ 45_000_000_000L/);
  assert.match(jobs, /TorrentTransfer\.Pieces pieces = STREAMS\.get\(current\.transfer\)/,
    'the loopback source waits for the scheduled worker to publish its reader');
  assert.match(smoke, /LibVLC attaches before the queued torrent copy completes/);
  assert.match(smoke, /playerStreamTrace\(screen\)/,
    'a stalled play attempt must say whether LibVLC connected to its loopback range server');
  assert.match(streamServer, /sourceOpenCount\.incrementAndGet\(\)/);
  assert.match(streamServer, /bytesServed\.addAndGet\(count\)/);
});

test('the torrent player exposes immersive fullscreen and LibVLC playback adjustments', () => {
  assert.match(player, /bars\.hide\(android\.view\.WindowInsets\.Type\.systemBars\(\)\)/);
  assert.match(player, /SYSTEM_UI_FLAG_IMMERSIVE_STICKY/);
  assert.match(player, /fullScreenOverlay = Ui\.action\(this, "Exit fullscreen"/);
  assert.match(player, /stage\.setLayoutParams\(fullScreen \|\| landscape/);
  assert.match(player, /PLAYBACK_RATE_LABELS = \{"0\.5×", "0\.75×", "1× Normal", "1\.25×", "1\.5×", "2×"\}/);
  assert.match(player, /getAudioTracks\(\)/);
  assert.match(player, /getSpuTracks\(\)/);
  assert.match(player, /setAspectRatio\(aspectRatio\(which\)\)/);
  assert.match(player, /torrentTransferStatus\(\)/,
    'the player reports observed torrent receive rate and active peer connections instead of percent alone');
});

test('torrent downloads pipeline blocks and consume available peers concurrently', () => {
  assert.match(network, /MAX_IN_FLIGHT_BLOCKS\s*=\s*32/);
  assert.match(network, /sent - received < MAX_IN_FLIGHT_BLOCKS/);
  assert.match(transfer, /MAX_PARALLEL_PEERS\s*=\s*3/);
  assert.match(transfer, /pieces\.claim\(\)/);
  assert.match(transfer, /pieces\.release\(wanted\)/);
  assert.match(transfer, /synchronized \(output\)/,
    'concurrent peer writers serialize RandomAccessFile seeks and writes');
  const host = fs.readFileSync(path.join(__dirname, 'HostChecks.java'), 'utf8');
  assert.match(host, /torrent downloader requests pieces from multiple peers concurrently/);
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
