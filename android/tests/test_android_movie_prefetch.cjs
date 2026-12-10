/* Android prewarms each returned source off the tap path and lets a tap use hash-matched warm peers. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {test} = require('node:test');

const root = path.join(__dirname, '..');
const api = fs.readFileSync(path.join(root, 'app/src/main/java/com/blackboxstream/mobile/V90Api.java'), 'utf8');
const network = fs.readFileSync(path.join(root, 'app/src/main/java/com/blackboxstream/mobile/TorrentNetwork.java'), 'utf8');
const transfer = fs.readFileSync(path.join(root, 'app/src/main/java/com/blackboxstream/mobile/TorrentTransfer.java'), 'utf8');
const port = fs.readFileSync(path.join(root, 'app/src/main/assets/v90-mobile/android-port.js'), 'utf8');

function between(text, start, end) {
  const from = text.indexOf(start);
  const to = text.indexOf(end, from + start.length);
  assert.ok(from >= 0 && to > from, `Missing source block ${start}`);
  return text.slice(from, to);
}

test('source lookup schedules every returned link for background peer discovery', () => {
  const search = between(api, 'private Reply search(', 'private void schedulePeerChecks(');
  const scheduler = between(api, 'private void schedulePeerChecks(', 'private synchronized Reply resolve(');
  assert.match(search, /for \(JSONObject source : distinct\.values\(\)\) sources\.put\(source\);\s*schedulePeerChecks\(sources\);/,
    'the complete title-specific source result is handed to the background checker');
  assert.match(scheduler, /for \(int i = 0; i < sources\.length\(\); i\+\+\)/,
    'all source rows are iterated rather than only the first visible page');
  assert.match(scheduler, /backgroundPeerChecks\.execute/,
    'tracker and peer I/O is not performed on the source-list request');
  assert.match(scheduler, /TorrentMeta\.magnet\(link\)[\s\S]*?network\.checkPeers\(request\)/,
    'magnets announce by their known info hash without resolving full metadata first');
  assert.match(scheduler, /key = "magnet:" \+ link/,
    'different source links with one hash can still contribute different tracker lists');
  assert.match(scheduler, /if \(descriptor\)[\s\S]*?loadManifest\(link,[\s\S]*?TorrentJobs\.cacheDescriptor\(app, meta\)[\s\S]*?network\.checkPeers\(meta\)/,
    'a .torrent URL is fetched to learn its hash and trackers before background discovery');
  assert.doesNotMatch(scheduler, /loadManifest\(link,[^\n]*true\)/,
    'magnet peer prefetch is no longer gated on resolving the manifest');
});

test('tracker discovery and responsive peer handshakes are parallel and bounded', () => {
  assert.match(network, /MAX_PARALLEL_TRACKERS\s*=\s*6/);
  assert.match(network, /new ExecutorCompletionService<>\(trackersInFlight\)/);
  assert.match(network, /announceTracker\(hash, link, left, until, timeoutMs\)/,
    'each tracker announce runs as its own bounded concurrent task');
  assert.match(network, /MAX_PEER_CHECKS\s*=\s*8/);
  assert.match(network, /MAX_WARM_PEERS\s*=\s*3/);
  assert.match(network, /new Peer\(address, hash, PREFETCH_IO_MS\)/,
    'background handshakes use a short timeout rather than blocking on every candidate');
  assert.match(network, /replacePeers\(hash, responsive\)/,
    'only successful exact-swarm handshakes are retained by the background check');
});

test('a source tap tries warmed peers before descriptor URLs and fresh discovery', () => {
  const resolve = between(network, 'TorrentMeta resolve(', 'private List<InetSocketAddress> peerHints(');
  assert.match(resolve, /firstPeers\(cachedPeers\(request\.hash\), MAX_WARM_PEERS\)[\s\S]*?for \(String exact : request\.exact\)/,
    'cached responsive peers get the first chance to supply hash-verified metadata');
  assert.match(resolve, /announce\(request\.hash, request\.trackers, Collections\.emptyList\(\), 1, until\)/,
    'a stale or empty cache falls back to fresh parallel tracker discovery');
  assert.match(resolve, /dht\(request\.hash/,
    'DHT remains available as a later discovery fallback');
  assert.match(network, /List<InetSocketAddress> warm = cachedPeers\(meta\.hash\);[\s\S]*?return warm\.isEmpty\(\) \? discoverFresh\(meta\) : warm;/);
  assert.match(transfer, /List<InetSocketAddress> warm = network\.warmed\(meta\);[\s\S]*?consume\(meta, pieces, out, network, stop, progress, warm\)/,
    'playback still tries warm peers before refreshing discovery');
});

test('a source tap has no foreground check gate and a newer tap replaces a slow one', () => {
  assert.doesNotMatch(port, /if \(state\.resolveId\) return toast\('Cancel the current source check first\.'/);
  assert.match(port, /const previousCancel = state\.findingCancel;\s*if \(previousCancel\) await previousCancel\(\);/,
    'the user can switch sources instead of waiting for the previous lookup');
  assert.match(port, /state\.sourceRequestId === requestId/,
    'a stale lookup cannot launch over a newer tap');
  assert.doesNotMatch(port, /showFinding\(`Checking complete manifest/);
  assert.doesNotMatch(port, /manifest_verified/,
    'the UI no longer waits for a separate verification marker before opening');
});
