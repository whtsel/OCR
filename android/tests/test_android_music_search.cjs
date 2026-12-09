const assert = require('node:assert/strict');
const {test} = require('node:test');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const search = require('../app/src/main/assets/v90-mobile/android-music-search.js');

test('ranking favors the row whose credited artist and title jointly match the query', () => {
  const unrelated = {track:'Fixture Track Alpha', artist:'Fixture Artist Delta', album:'Fixture Album Omega', duration:220};
  const expected = {track:'Fixture Track Alpha', artist:'Fixture Artist Beta Fixture Artist Gamma',
    album:'Fixture Album Sigma', duration:239};
  const rows = search.rank('Fixture Artist Beta Gamma Track Alpha', [[unrelated, expected]]);
  assert.deepEqual(rows[0], expected);
});

test('local fallback accepts exact or prefix title/artist matches, not album-only or edit-distance coincidences', () => {
  const albumOnly = {track:'Fixture Track Delta', artist:'Fixture Artist Theta', album:'Fixture Amber'};
  const nearSpelling = {track:'Fixture Ember', artist:'Fixture Artist Delta', album:'Fixture Album Theta'};
  const precise = {track:'Fixture Amber', artist:'Fixture Artist Delta', album:'Fixture Album Theta'};
  assert.deepEqual(search.confidentResults('Fixture Amber', [albumOnly, nearSpelling]), []);
  assert.deepEqual(search.confidentResults('Fixture Amber', [albumOnly, nearSpelling, precise]), [precise]);
  assert.deepEqual(search.confidentResults('Fixture Amb', [precise]), [precise]);
});

test('provider results are confidence-filtered against title and artist, never album metadata', () => {
  const expected = {id:'fixture0001', sourceId:'fixture0001', provider:'youtube_music',
    track:'Fixture Track Alpha', artist:'Fixture Artist Beta', album:'Fixture Album Gamma', duration:183};
  const albumOnly = {id:'fixture0002', sourceId:'fixture0002', provider:'youtube_music',
    track:'Fixture Track Delta', artist:'Fixture Artist Theta', album:'Fixture Artist Beta Track Alpha', duration:185};
  const weak = {track:'Fixture Track Alpha', artist:'Fixture Artist Delta'};
  const query = 'Fixture Artist Beta Track Alpha';
  assert.deepEqual(search.confidentProviderResults(query, [albumOnly, weak, expected]), [expected]);
  assert.equal(search.isConfident(query, [weak]), false);
});

test('sparse metadata enriches a local match without merging separate synthetic releases', () => {
  const firstRelease = {track:'Fixture Signal', artist:'Fixture Entity', album:'Fixture Set A', duration:195, source:'catalog'};
  const secondRelease = {track:'Fixture Signal', artist:'Fixture Entity', album:'Fixture Set B', duration:197,
    catalogTrackId:'fixture-set-b:1:4'};
  const metadata = {title:'Fixture Signal', artist:'Fixture Entity', listing:'https://example.invalid/recording/fixture'};
  const rows = search.rank('Fixture Entity Fixture Signal', [[firstRelease, secondRelease], [metadata]], 30);
  assert.equal(rows.length, 2);
  assert.equal(rows[0].album, 'Fixture Set A');
  assert.ok(rows.some(row => row.album === 'Fixture Set B' && row.duration === 197));
  assert.equal(rows[0].listing, metadata.listing);
});

test('ranking is Unicode-normalized, stable for ties, and retains provider IDs', () => {
  const first = {id:'fixture0001', ytId:'fixture0001', sourceId:'fixture0001', provider:'youtube_music',
    track:'Café Fixture', artist:'Résumé Fixture', album:'Fixture Shelf'};
  const second = {id:'fixture0002', track:'Cafe Fixture', artist:'Resume Fixture', album:'Fixture Shelf'};
  assert.equal(search.normalize('Café Fixture — Résumé'), 'cafe fixture resume');
  const rows = search.rank('Cafe Fixture', [[first, second]], 1);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].id, 'fixture0001');
  assert.equal(rows[0].ytId, 'fixture0001');
  assert.equal(rows[0].sourceId, 'fixture0001');
  assert.equal(rows[0].provider, 'youtube_music');
  assert.equal(search.selectedProviderId(rows[0]), 'fixture0001');
});

test('non-Latin provider results survive the search ranking', () => {
  const row = {id:'abcDEF12345', ytId:'abcDEF12345', sourceId:'abcDEF12345', provider:'youtube_music',
    title:'夜に駆ける', track:'夜に駆ける', artist:'YOASOBI', album:'THE BOOK', duration:261};
  assert.equal(search.normalize('夜に駆ける'), '夜に駆ける');
  assert.deepEqual(search.providerResults('夜に駆ける', [row]), [row]);
});

test('artist searches and provider-corrected song spellings keep valid ranked hits', () => {
  const corrected = {id:'abcDEF12345', sourceId:'abcDEF12345', provider:'youtube_music',
    title:'Blinding Lights', track:'Blinding Lights', artist:'The Weeknd', album:'', duration:0};
  assert.equal(search.isConfident('Blinding Lites', [corrected]), false);
  assert.deepEqual(search.providerResults('Blinding Lites', [corrected]), [corrected]);
  assert.equal(search.selectedProviderId(search.providerResults('Blinding Lites', [corrected])[0]), 'abcDEF12345');

  const artistHit = {id:'defABC12345', sourceId:'defABC12345', provider:'youtube_music',
    title:'Last Last', track:'Last Last', artist:'Burna Boy'};
  assert.deepEqual(search.providerResults('Burna Boy', [artistHit]), [artistHit]);
  assert.deepEqual(search.providerResults('Burna Boy', [{...artistHit, sourceId:'invalid', id:'invalid'}]), []);
});

test('YouTube Music artwork reaches the shared renderer and native cover proxy', () => {
  const source = 'https://lh3.googleusercontent.com/ytm-cover=w544-h544-l90-rj';
  const cover = search.safeArtwork(source);
  assert.match(cover, /^\/api\/cover\?url=/);
  assert.equal(new URL(cover, 'https://blackbox.invalid').searchParams.get('url'), source);
  assert.equal(search.safeArtwork('https://example.invalid/not-a-cover.jpg'), '');
  assert.equal(search.safeArtwork('//example.invalid/not-a-cover.jpg'), '');
  assert.equal(search.safeArtwork('/offline-music/mix.svg'), '/offline-music/mix.svg');
  assert.equal(search.safeArtwork('/bad\\path.svg'), '');
  assert.equal(search.safeArtwork('/bad\npath.svg'), '');
  const sparse = {provider:'youtube_music', sourceId:'abcDEF12345', title:'Fixture Song', artist:'Fixture Artist'};
  const candidates = search.artworkCandidates(sparse);
  assert.equal(candidates.length, 2, 'a valid provider recording ID should supply YouTube thumbnail host fallbacks');
  assert.equal(new URL(candidates[0], 'https://blackbox.invalid').searchParams.get('url'),
    'https://i.ytimg.com/vi/abcDEF12345/hqdefault.jpg');
  assert.equal(new URL(candidates[1], 'https://blackbox.invalid').searchParams.get('url'),
    'https://img.youtube.com/vi/abcDEF12345/hqdefault.jpg');
  assert.equal(search.artworkFor(sparse), candidates[0]);
  assert.deepEqual(search.artworkCandidates({...sparse, thumbnail:source, artwork:'https://example.invalid/no.jpg'}),
    [cover, ...candidates], 'artwork fallback order should keep safe source artwork before YouTube ID thumbnails');
  assert.equal(search.artworkCandidates({...sparse, provider:'catalog', sourceId:'invalid'}).length, 0,
    'an invalid source ID must not be interpolated into an image URL');

  const app = fs.readFileSync(path.resolve(__dirname, '../app/src/main/assets/v90/app.js'), 'utf8');
  const start = app.indexOf('safeArtwork=e=>');
  const end = app.indexOf(';function animeToMovie', start);
  assert(start >= 0 && end > start, 'the shared v90 safeArtwork renderer must remain present');
  const renderer = vm.runInNewContext(`(${app.slice(start + 'safeArtwork='.length, end)})`, {
    URL, encodeURIComponent, location:{origin:'https://blackbox.invalid'},
    window:{bbxAndroidMusicSearch:search},
  });
  assert.equal(renderer(source), cover, 'search result cards must use the validated Android artwork helper');
  assert.equal(renderer('https://example.invalid/not-a-cover.jpg'), '');
  const searchRenderStart = app.indexOf('function renderMusicSearchResults');
  const searchRenderEnd = app.indexOf('async function searchMusic', searchRenderStart);
  assert(searchRenderStart >= 0 && searchRenderEnd > searchRenderStart);
  assert.match(app.slice(searchRenderStart, searchRenderEnd), /safeArtwork\(i\.thumbnail\)/,
    'the shared search renderer must sanitize provider artwork before assigning it to an image');

  const activity = fs.readFileSync(path.resolve(__dirname,
    '../app/src/main/java/com/blackboxstream/mobile/V90Activity.java'), 'utf8');
  assert(activity.includes('ART_HOSTS') && activity.includes('"lh3.googleusercontent.com"')
      && activity.includes('"yt3.ggpht.com"'),
    'the native same-origin artwork proxy must allow YouTube Music thumbnail hosts');
  assert.match(activity, /for \(int redirects = 0; redirects <= 3; redirects\+\+\)/,
    'the artwork proxy should follow only a small number of validated image redirects');
  assert.match(activity, /ART_HOSTS\.contains\(uri\.getHost\(\)\)/,
    'redirect targets must stay on the explicit trusted artwork host list');
});

test('Android provider cards display only per-row genres and repair missing or failed artwork', () => {
  const mobile = fs.readFileSync(path.resolve(__dirname,
    '../app/src/main/assets/v90-mobile/android-music.js'), 'utf8');
  const start = mobile.indexOf('const results = search.rank(text, [sourceRows], 30)');
  const end = mobile.indexOf("renderMusicSearchResults(results, 'audio', '');", start);
  assert(start >= 0 && end > start, 'Android Find should normalize each provider result before rendering');
  const render = mobile.slice(start, end + "renderMusicSearchResults(results, 'audio', '');".length);
  assert.match(render, /thumbnail:search\.artworkFor\?\.\(row\)/,
    'a missing provider image should use a trusted thumbnail for that exact source ID');
  assert.match(render, /genre:typeof row\.genre === 'string' \? row\.genre\.trim\(\) : ''/,
    'an inferred search genre must not be copied to every result');
  assert.doesNotMatch(render, /inferSearchGenre|inferMusicGenre/);
  assert.match(mobile, /decorateSearchResultCards\?\.\(results, grid\)/,
    'image failures should become a readable title-and-artist fallback card');
});

test('source selection accepts only valid YouTube Music IDs', () => {
  const valid = {provider:'youtube_music', sourceId:'invalid', ytId:'abcDEF12345', id:'fixture0001'};
  assert.equal(search.selectedProviderId(valid), 'abcDEF12345');
  assert.equal(search.selectedProviderId({...valid, ytId:'invalid'}), 'fixture0001');
  assert.equal(search.selectedProviderId({...valid, provider:'catalog'}), '');
  assert.equal(search.selectedProviderId({...valid, sourceId:'invalid', ytId:'invalid', id:'invalid'}), '');
});
