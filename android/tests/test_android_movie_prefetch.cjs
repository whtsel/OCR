/* Android prewarms every source row off the tap path and lets a later tap replace a slow one. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {test} = require('node:test');

const root = path.join(__dirname, '..');
const api = fs.readFileSync(path.join(root, 'app/src/main/java/com/blackboxstream/mobile/V90Api.java'), 'utf8');
const network = fs.readFileSync(path.join(root, 'app/src/main/java/com/blackboxstream/mobile/TorrentNetwork.java'), 'utf8');
const port = fs.readFileSync(path.join(root, 'app/src/main/assets/v90-mobile/android-port.js'), 'utf8');

function between(text, start, end) {
  const from = text.indexOf(start);
  const to = text.indexOf(end, from + start.length);
  assert.ok(from >= 0 && to > from, `Missing source block ${start}`);
  return text.slice(from, to);
}

test('source lookup schedules every returned link for background metadata and peer discovery', () => {
  const search = between(api, 'private Reply search(', 'private void schedulePeerChecks(');
  const scheduler = between(api, 'private void schedulePeerChecks(', 'private synchronized Reply resolve(');
  assert.match(search, /for \(JSONObject source : distinct\.values\(\)\) sources\.put\(source\);\s*schedulePeerChecks\(sources\);/,
    'the complete title-specific source result is handed to the background checker');
  assert.match(scheduler, /for \(int i = 0; i < sources\.length\(\); i\+\+\)/,
    'all source rows are iterated rather than only the first visible page');
  assert.match(scheduler, /backgroundPeerChecks\.execute/,
    'tracker and metadata I/O is not performed on the source-list request');
  assert.match(scheduler, /loadManifest\(link,[\s\S]*?true\)/,
    'the exact manifest is warmed while discovered peers are retained');
  assert.match(scheduler, /TorrentJobs\.cacheDescriptor\(app, meta\)/);
  assert.match(scheduler, /checkPeers\(meta\)/,
    'tracker peers are handshaken in the background before the user taps when possible');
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

test('warmed peers are tried before a fresh tracker lookup', () => {
  assert.match(network, /addUnique\(candidates, cachedPeers\(request\.hash\)\)/);
  assert.match(network, /List<InetSocketAddress> warm = cachedPeers\(meta\.hash\);[\s\S]*?return warm\.isEmpty\(\) \? discoverFresh\(meta\) : warm;/);
});
