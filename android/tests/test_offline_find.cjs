/* Regression checks against v90's shipped catalogue and genre picks. No network or audio. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const assets = path.resolve(__dirname, '../app/src/main/assets/v90');
const mobileAssets = path.resolve(__dirname, '../app/src/main/assets/v90-mobile');
const offlineMusicPath = path.resolve(__dirname, '../app/src/offlineMusic/assets/v90-offline/offline-music.js');
const offlineMusicSource = fs.readFileSync(offlineMusicPath, 'utf8');
const offlinePanels = fs.readFileSync(path.resolve(__dirname,
  '../app/src/offlineMusic/assets/v90-offline/music-panels.html'), 'utf8');
const offlineStyles = fs.readFileSync(path.resolve(__dirname,
  '../app/src/offlineMusic/assets/v90-offline/offline-music.css'), 'utf8');
const offlineLibrarySource = fs.readFileSync(path.resolve(__dirname,
  '../app/src/main/java/com/blackboxstream/mobile/OfflineMusicLibrary.java'), 'utf8');
const offlinePlayerSource = fs.readFileSync(path.resolve(__dirname,
  '../app/src/main/java/com/blackboxstream/mobile/OfflineMusicPlayer.java'), 'utf8');
const offlineServiceSource = fs.readFileSync(path.resolve(__dirname,
  '../app/src/main/java/com/blackboxstream/mobile/OfflineMusicService.java'), 'utf8');
const read = name => fs.readFileSync(path.join(assets, name), 'utf8');
const realm = vm.createContext({inferMusicGenre: () => 'Trending Now'});
realm.window = realm;
const originals = read('app.js');
function sourceFrom(marker, endAt) {
  const start = originals.indexOf(marker);
  const end = originals.indexOf(endAt, start + marker.length);
  assert(start >= 0 && end > start, `Missing pinned v90 source: ${marker}`);
  return originals.slice(start, end);
}
vm.runInContext(sourceFrom('const MUSIC_GENRES_V50=', ';') + ';\n' +
  sourceFrom('function musicTextNorm(', 'function musicGenreRecord('), realm);
for (const name of ['music-catalog-v64.js', 'music-albums-v64.js']) {
  vm.runInContext(read(name), realm, {filename:name});
}
const mobileSearchPath = path.join(mobileAssets, 'android-music-search.js');
vm.runInContext(fs.readFileSync(mobileSearchPath, 'utf8'), realm, {filename:mobileSearchPath});
const file = path.resolve(__dirname, '../app/src/offlineMusic/assets/v90-offline/offline-find.js');
vm.runInContext(fs.readFileSync(file,'utf8'), realm, {filename:file});
const find = realm.BbxOfflineFind;
let search;
test.before(async () => {
  const catalogue = await realm.loadMusicAlbumCatalogV63();
  const picks = vm.runInContext('MUSIC_GENRES_V50.flatMap(genre => genre.results)', realm);
  search = find.index(catalogue.albums, realm.musicAlbumTracksV63, picks);
});

test('Joro is returned as the real curated single in a submitted or instant search', () => {
  for (const limit of [7,30]) {
    const got = search('Joro Wizkid', limit);
    assert.deepEqual(Array.from(got.songs, t => [t.title,t.artist,t.id]), [['Joro','Wizkid','705337482']]);
    assert.equal(got.curatedHits[0], got.songs[0]);
    assert.equal(got.albums.length, 0, 'Do not invent albums from picks');
  }
});

test('Calm Down keeps both album recordings, and a duet query does not return the solo', () => {
  const rows = search('Calm Down Rave & Roses Ultra').tracks;
  assert.deepEqual(Array.from(rows, t => [t.duration,t.catalogTrackId]), [
    [220,'d432510347:1:4'], [239,'d432510347:1:22'],
  ]);
  assert.equal(find.credits(rows[0]), 'Rema');
  assert.equal(find.credits(rows[1]), 'Rema & Selena Gomez');
  assert.equal(rows[1].artist, 'Rema', 'Display must not change the stored recording key');
  const duet = search('Calm Down Selena Gomez');
  assert.deepEqual(Array.from(duet.songs, t => t.duration), [239,239]);
  assert.equal(duet.curatedHits[0].id, '1873297197');
  assert.equal(duet.tracks[0].catalogTrackId, 'd432510347:1:22');
});

test('Title, artist, release and punctuation normalize without fuzzy substitutions', () => {
  const query = 'Black Sherif — The Homeless Song (Official Audio)';
  assert.equal(search(query).songs[0].catalogTrackId, 'd363110777:1:1');
  assert.equal(search('Me & U Tems').tracks[0].catalogTrackId, 'd596953982:1:15');
  assert.equal(search('Espresso Short n’ Sweet').songs[0].catalogTrackId, '1752214909:1:7');
  assert.equal(search('Tyla Wate', 7).songs[0].track, 'Water');
  assert.equal(search('Kelvin boy').songs.length, 0, 'The included catalogue does not invent a Kelvyn Boy match');
  assert.equal(search('zzzz no such recording').songs.length, 0);
  assert.equal(search('Joro Beyoncé').songs.length, 0);
});

test('Instant, submitted, and genre Find use the strict connection-aware source policy', () => {
  assert.match(offlineMusicSource, /search:\s*query\s*=>\s*searchMusicFind\(query,\s*7\)/,
    'the suggestion path must use the same source policy as submitted search');
  assert.match(offlineMusicSource, /getCachedMusicSearchResults\s*=\s*async query\s*=>\s*\(await searchMusicFind\(query,\s*30\)\)\.songs/,
    'genre-page searches must use the same source policy');
  assert.match(offlineMusicSource, /find\.searchForConnection\(text/,
    'Find must select online or saved-download search based on connectivity');
  assert.match(offlineMusicSource, /connected:data\.connected !== false/,
    'connected searches must not be routed through the offline library');
  assert.match(offlineMusicSource, /downloads:saved/,
    'offline searches must use only rows saved on this device');
  const submitted = offlineMusicSource.indexOf('searchMusic = async (...args) => {');
  assert.notEqual(submitted, -1, 'submitted Find must replace the structured-catalogue search');
  assert.match(offlineMusicSource.slice(submitted), /await searchMusicFind\(query,\s*30\)/,
    'submitted Find must use the connection-aware search path');
  assert.match(offlineMusicSource, /selectedProviderId\(item\)/,
    'online results must retain a validated YouTube Music source ID');
  assert.match(offlineMusicSource, /`youtube:\$\{source\}`/,
    'provider IDs must form a distinct offline recording reference');
  assert.match(offlineMusicSource, /const action = offlineSaved \? 'Play' : track\.source \? 'Download' : 'Queue'/,
    'saved offline matches must play; online provider results must offer download');
  assert.match(offlineMusicSource, /appendOneMusicTrackToQueue = item => \{[\s\S]*?item\?\.offlineSavedKey[\s\S]*?play\('play', row\.key\)/,
    'the saved-download action on an offline result must play the exact saved file');
  assert.match(offlineMusicSource, /Online: search YouTube Music/,
    'the connected-mode UI must identify the online source');
  assert.match(offlineMusicSource, /Offline: search songs already saved/,
    'the offline-mode UI must state that only saved songs are searchable');
});

test('Find cards use source artwork fallbacks and never borrow a query-wide genre', () => {
  const rendererStart = offlineMusicSource.indexOf('renderMusicSearchResults = ((original) => (tracks, type)');
  const rendererEnd = offlineMusicSource.indexOf('const albumCache = new WeakMap()', rendererStart);
  assert(rendererStart >= 0 && rendererEnd > rendererStart, 'the offline result-card renderer should be patched');
  const renderer = offlineMusicSource.slice(rendererStart, rendererEnd);
  assert.match(renderer, /thumbnail:matcher\?\.artworkFor\?\.\(track\)/,
    'each card should use a validated provider thumbnail or a provider-ID artwork fallback');
  assert.match(renderer, /original\(rows, type, ''\)/,
    'the shared v90 renderer must not fill missing per-track genres from the query');
  assert.match(renderer, /decorateSearchResultCards\?\.\(rows, id\('musicTorrGrid'\)\)/,
    'failed artwork should fall back to a distinct title-and-artist card instead of a blank area');
  assert.match(renderer, /genre:typeof track\.genre === 'string' \? track\.genre\.trim\(\) : ''/,
    'only genre metadata attached to the individual recording may be displayed');
  const submit = offlineMusicSource.indexOf('searchMusic = async (...args) => {');
  assert.notEqual(submit, -1);
  const results = offlineMusicSource.slice(submit);
  assert.match(results, /renderMusicSearchResults\(result\.songs, 'audio', ''\)/,
    'live and saved results must render without a search-level genre fallback');
  assert.doesNotMatch(results.slice(0, results.indexOf('const artwork = track =>')), /inferMusicGenre|inferSearchGenre/,
    'Find must not infer a recording genre from the query or artist');
  assert.match(offlineMusicSource, /Track-level genres appear only when the source provides one/,
    'the provider note should explain why unknown genres are not guessed');
  const instant = fs.readFileSync(path.resolve(__dirname,
    '../app/src/offlineMusic/assets/v90-offline/offline-find.js'), 'utf8');
  assert.match(instant, /matcher\?\.artworkFor\?\.\(item\)/,
    'instant Find rows should use the same safe source-ID artwork fallback');
  assert.match(instant, /img\.onerror = \(\) => \{ img\.remove\(\); cover\.classList\.add\('is-empty-v76'\)/,
    'instant Find rows should remain identifiable when both thumbnails fail');
});

test('Collection shows saved albums and singles with Shuffle, without generated playlists or a saved-song section', () => {
  assert.match(offlinePanels, /<h2 id="om-releases-title">Albums &amp; singles<\/h2>/,
    'Collection should contain one albums-and-singles section');
  assert.match(offlinePanels, /id="om-collection-shuffle"[^>]*>Shuffle<\/button>/,
    'Collection should expose its all-saved-music Shuffle action');
  assert.match(offlinePanels, /id="om-releases" class="om-cards"/);
  assert.doesNotMatch(offlinePanels, /Album playlists|id="om-playlists"|id="om-new-playlist"|<h2>Saved songs<\/h2>/,
    'Collection should not add playlist or saved-song sections');
  assert.doesNotMatch(offlineMusicSource, /title:'My Album'|dataset\.omDefaultAlbum/,
    'Collection should not invent a separate My Album card');
  assert.match(offlineMusicSource, /const single = !track\.album \|\| track\.total === 1 \|\| norm\(track\.album\) === norm\(track\.title\)/,
    'single releases should be shown as singles rather than merged into a saved-song list');
  assert.match(offlineMusicSource, /release\.dataset\.omReleaseAlbum = track\.album/,
    'album cards should expose their release identity for playback and offline smoke checks');
  assert.match(offlineMusicSource, /release\.dataset\.omTrackKeys = JSON\.stringify\(sorted\.map\(row => row\.key\)\)/,
    'album cards should retain the exact saved track keys they can play');
  assert.match(offlineMusicSource, /single\.dataset\.omTrackKeys = JSON\.stringify\(\[track\.key\]\)/,
    'single cards should retain the exact saved track key they can play');
  assert.match(offlineMusicSource, /shuffle\.dataset\.omTrackKeys = JSON\.stringify\(songs\.map\(track => track\.key\)\)/,
    'Shuffle should retain exact metadata for every saved recording without removing any audio');
  assert.match(offlineMusicSource, /shuffle\.onclick = \(\) => playList\(shuffled\(saved\(\)\)\)/,
    'Shuffle should play every saved recording in a newly randomized order');
  assert.match(offlineMusicSource, /more\.onclick = \(\) => \{ visibleLimit \+= libraryPageSize; renderCollection\(\); \}/,
    'large collections should remain fully accessible without adding a separate section');
});

test('Downloads retains editable user playlists with distinct saved-track cover art', () => {
  assert.match(offlineMusicSource, /function playlistCard\(list\)/,
    'Download playlists should retain their controls after being removed from Collection');
  assert.match(offlineMusicSource, /coverTracks\.map\(artwork\)/,
    'playlist covers must be assembled from saved track artwork rather than a shared generic cover');
  assert.match(offlineMusicSource, /id\('om-download-playlists'\)\.replaceChildren\([^\n]*playlistCard/,
    'Downloads should keep showing every persisted user playlist');
  assert.match(offlineMusicSource, /const action = editingPlaylistId \? 'playlist-update' : 'playlist-add'/,
    'the editor must add new playlists or update existing membership through the native bridge');
  assert.match(offlineMusicSource, /keys\.length > 120/,
    'the editor must enforce the native playlist-size limit before sending a change');
  assert.match(offlinePanels, /id="om-download-playlists"/);
  assert.match(offlinePanels, /id="om-download-new-playlist"/);
  assert.match(offlineStyles, /\.om-playlist-cover\[data-count="2"\]/,
    'multi-track artwork should display as a responsive playlist-cover mosaic');

  const start = offlineLibrarySource.indexOf('case "playlist-update"');
  const end = offlineLibrarySource.indexOf('case "playlist-remove"', start);
  assert(start >= 0 && end > start, 'the existing native playlist persistence bridge must support edits');
  const update = offlineLibrarySource.slice(start, end);
  assert.match(update, /playlists = updated/);
  assert.doesNotMatch(update, /entries\.(?:remove|clear|put|putAll)|file\([^)]*\)\.delete/,
    'playlist membership edits must never remove saved records or audio files');
});

test('The persistent mini-player can stop playback while Settings stays scrollable and cancellable', () => {
  assert.match(offlinePanels, /id="om-mini-stop"[^>]*aria-label="Stop playback"/,
    'the mini-player should expose a Stop action outside the Music screens');
  assert.match(offlineMusicSource, /id\('om-stop'\)\.onclick = id\('om-mini-stop'\)\.onclick = stopPlayback/,
    'mini-player Stop and Now Playing Stop should use the same native stop action');
  assert.match(offlineMusicSource, /id\('closeSettings'\).*aria-label', 'Close settings'/,
    'the settings dismiss control should remain accessible');
  assert.match(offlineStyles, /#settingsWrap \.modal\s*\{[^}]*100dvh[^}]*om-chrome-clearance/,
    'the settings scroller should reserve room for the fixed mini-player and tabs');
  assert.match(offlineStyles, /#settingsWrap \.modal-head\s*\{[^}]*position:\s*sticky/,
    'the settings close control should remain visible while its content scrolls');
});

test('Saved playback continues after transient, duck, and permanent focus interruptions without focus-status messaging', () => {
  assert.match(offlinePlayerSource, /AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK/,
    'transient and duck interruptions should use the recoverable focus state');
  assert.match(offlinePlayerSource, /action == FocusAction\.INTERRUPT[\s\S]*?media\.pause\(\)/,
    'the native player must pause while another app owns focus');
  assert.match(offlinePlayerSource, /action == FocusAction\.RESUME[\s\S]*?start\(\)/,
    'a focus gain may restart the player only through its normal readiness and focus checks');
  assert.match(offlinePlayerSource, /action == FocusAction\.PERMANENT_LOSS[\s\S]*?media\.pause\(\)[\s\S]*?releaseAudioFocus\(\)[\s\S]*?scheduleFocusRetry\(\)/,
    'permanent focus loss must retain playback intent and retry until focus returns');
  assert.match(offlinePlayerSource, /private void retryFocus\(\)[\s\S]*?requestFocus\(\)[\s\S]*?FocusAction\.RESUME/,
    'the saved song must recover even if Android does not send a gain callback after permanent loss');
  assert.match(offlinePlayerSource, /focusRecovery\.interrupted\(\)\) focusRecovery\.requestResume\(\)/,
    'an explicit Play while a track is opening during an interruption should continue when focus returns');
  assert.match(offlinePlayerSource, /\.put\("playWhenReady", playWhenReady\)/);
  assert.match(offlineMusicSource, /player\.playing \|\| player\.playWhenReady/,
    'the play control should remain a Pause control while continuation is pending, without a system explanation');
  assert.match(offlineServiceSource, /!player\.waitingForFocus\(\)\) main\.postDelayed\(idle, PAUSE_TIMEOUT\)/,
    'the playback service must retain the song while focus recovery is pending');
  assert.doesNotMatch(offlinePlayerSource, /Audio is in use\. Try Play again/);
  assert.doesNotMatch(offlinePlayerSource, /\.put\("interrupted"/);
  assert.doesNotMatch(offlineMusicSource, /Paused for another app/,
    'audio-focus events should not be explained in the user-facing player');
});

test('Online Find returns source results only, even when empty, and propagates source errors', async () => {
  const row = {id:'abcDEF12345', ytId:'abcDEF12345', sourceId:'abcDEF12345', provider:'youtube_music',
    title:'Odo', track:'Odo', artist:'Kelvyn Boy', album:'', duration:0};
  const download = {state:'saved', key:'saved-key', ref:'youtube:abcDEF12345', title:'Odo', artist:'Kelvyn Boy'};
  let usedDownloads = false;
  const result = await find.searchForConnection('Kelvin boy', {connected:true,
    downloads:() => { usedDownloads = true; return [download]; }, provider:async () => [row], limit:7});
  assert.equal(result.source, 'youtube_music');
  assert.equal(result.artists[0].name, 'Kelvyn Boy');
  assert.equal(result.songs[0].track, 'Odo');
  assert.equal(result.songs[0].sourceId, 'abcDEF12345');
  assert.equal(result.songs[0].album, '', 'Optional album metadata must not discard a provider hit');
  assert.equal(result.songs[0].duration, 0, 'The selected source ID can identify a provider result without duration metadata');
  assert.equal(usedDownloads, false, 'connected searches must not show saved or catalogue fallback results');

  const empty = await find.searchForConnection('Joro Wizkid', {connected:true,
    downloads:() => [download], provider:async () => [], limit:7});
  assert.equal(empty.source, 'youtube_music');
  assert.deepEqual(Array.from(empty.songs), [], 'an online miss must not be filled from the packaged catalogue');
  await assert.rejects(find.searchForConnection('Joro Wizkid', {connected:true,
    downloads:() => [download], provider:async () => { throw new Error('source unavailable'); }}), /source unavailable/);
});

test('Offline Find searches only already-saved recordings, including title, artist, and album', async () => {
  const library = [
    {state:'saved', key:'saved-key', ref:'youtube:abcDEF12345', title:'Odo', artist:'Kelvyn Boy', album:'Rare Love', seconds:198, source:'abcDEF12345'},
    {state:'queued', key:'queued-key', ref:'pick:705337482', title:'Joro', artist:'Wizkid', album:'Made in Lagos', seconds:173},
    {state:'failed', key:'failed-key', ref:'youtube:ZYXWVUTSRQP', title:'Popular Song', artist:'Famous Artist', album:'Hits', seconds:180},
  ];
  let usedProvider = false;
  const result = await find.searchForConnection('Kelvyn', {connected:false, downloads:() => library,
    provider:async () => { usedProvider = true; return []; }, limit:7});
  assert.equal(result.source, 'downloads');
  assert.equal(result.songs.length, 1);
  assert.equal(result.songs[0].title, 'Odo');
  assert.equal(result.songs[0].ref, 'youtube:abcDEF12345');
  assert.equal(result.songs[0].offlineSavedKey, 'saved-key');
  assert.equal(result.songs[0].provider, 'offline_saved');
  assert.equal(result.artists[0].name, 'Kelvyn Boy');
  assert.equal(usedProvider, false, 'offline searches must not make a provider request');
  assert.equal(find.downloadedResults('Rare Love', library).songs[0].title, 'Odo', 'saved album names may find a downloaded song');
  assert.deepEqual(Array.from(find.downloadedResults('Joro Wizkid', library).songs), [],
    'queued items and included-catalogue matches are not searchable offline');
  assert.equal(search('Joro Wizkid').songs[0].title, 'Joro', 'the fixture catalogue deliberately contains this excluded offline hit');
});

test('An exact artist retains its album catalogue, and Unicode titles remain searchable', () => {
  const artist = search('Black Sherif');
  assert.equal(artist.artistExact.name, 'Black Sherif');
  assert(artist.albums.some(a => a.title === 'IRON BOY'));
  const album = search('Short n Sweet');
  assert.equal(album.exactAlbum.id, '1752214909');
  assert.equal(album.exactAlbum.rawTracks[6][0], 'Espresso');
  assert.equal(search('オリオン YOASOBI').songs[0].track, 'オリオン');
  assert.equal(search('!?!?').songs.length, 0);
});
