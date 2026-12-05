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

test('Instant, submitted, and genre Find searches are wired to hybrid provider-first results', () => {
  assert.match(offlineMusicSource, /search:\s*query\s*=>\s*searchMusicFind\(query,\s*7\)/,
    'the suggestion path must search YouTube Music before the local catalogue');
  assert.match(offlineMusicSource, /getCachedMusicSearchResults\s*=\s*async query\s*=>\s*\(await searchMusicFind\(query,\s*30\)\)\.songs/,
    'genre-page searches must use the same provider-first search');
  const submitted = offlineMusicSource.indexOf('searchMusic = async (...args) => {');
  assert.notEqual(submitted, -1, 'submitted Find must replace the structured-catalogue early return');
  assert.match(offlineMusicSource.slice(submitted), /await searchMusicFind\(query,\s*30\)/,
    'submitted Find must run the hybrid search before rendering');
  assert.match(offlineMusicSource, /selectedProviderId\(item\)/,
    'provider results must retain a validated YouTube Music source ID');
  assert.match(offlineMusicSource, /`youtube:\$\{source\}`/,
    'provider IDs must form a distinct offline recording reference');
  assert.match(offlineMusicSource, /const action = track\.source \? 'Download' : 'Queue'/,
    'a live result should offer an explicit download action rather than only an abstract queue action');
});

test('A YouTube Music spelling correction supplies artist and song hits ahead of the local miss', async () => {
  const row = {id:'abcDEF12345', ytId:'abcDEF12345', sourceId:'abcDEF12345', provider:'youtube_music',
    title:'Odo', track:'Odo', artist:'Kelvyn Boy', album:'', duration:0};
  const result = await find.hybrid('Kelvin boy', {
    local:async (query, limit) => search(query, limit),
    provider:async () => [row], limit:7,
  });
  assert.equal(result.source, 'youtube_music');
  assert.equal(result.artists[0].name, 'Kelvyn Boy');
  assert.equal(result.songs[0].track, 'Odo');
  assert.equal(result.songs[0].sourceId, 'abcDEF12345');
  assert.equal(result.songs[0].album, '', 'Optional album metadata must not discard a provider hit');
  assert.equal(result.songs[0].duration, 0, 'The selected source ID can identify a provider result without duration metadata');
});

test('An empty or unavailable provider falls back to the included catalogue', async () => {
  const local = async (query, limit) => search(query, limit);
  for (const provider of [async () => [], async () => { throw new Error('offline'); }]) {
    const result = await find.hybrid('Joro Wizkid', {local, provider, limit:7});
    assert.equal(result.source, 'catalogue');
    assert.equal(result.songs[0].track, 'Joro');
  }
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
