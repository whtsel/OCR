const assert = require('node:assert/strict');
const {test} = require('node:test');
const search = require('../app/src/main/assets/v90-mobile/android-music-search.js');

test('ranking prioritizes matching title and credited artist over a title-only result', () => {
  const wrong = {track:'Calm Down', artist:'Another Artist', album:'Summer Hits', duration:220};
  const correct = {track:'Calm Down', artist:'Rema & Selena Gomez', album:'Rave & Roses Ultra', duration:239};
  assert.deepEqual(search.rank('Rema Selena Gomez Calm Down', [[wrong, correct]])[0], correct);
});

test('typed album and artist searches expand into ordered, fully identified song rows', () => {
  const album = {id:'album-17', title:'Night Transit', artist:'North Signal', artwork:'https://i.ytimg.com/cover.jpg',
    genre:'Electronic', rawTracks:[
      ['Quiet Signal', 'North Signal', 185, 1, 1, false],
      ['Last Platform', 'North Signal & Vela', 211, 2, 1, true],
    ]};
  const albumQuery = search.expandTypedResults('Night Transit', {albums:[album], artists:[], songs:[]});
  assert.equal(search.typedIntent('Night Transit', {albums:[album], artists:[], songs:[]}), 'album');
  assert.equal(albumQuery.intent, 'album');
  assert.deepEqual(albumQuery.rows.map(row => row.track), ['Quiet Signal', 'Last Platform']);
  assert.equal(albumQuery.rows[1].catalogTrackId, 'album-17:1:2');
  assert.equal(albumQuery.rows[1].artist, 'North Signal & Vela');
  assert.equal(albumQuery.rows[1].album, 'Night Transit');
  assert.equal(albumQuery.rows[1].duration, 211);
  assert.equal(albumQuery.rows[1].explicit, true);

  const artistIndex = {albums:[], artists:[{name:'North Signal'}], songs:[]};
  const artistQuery = search.expandTypedResults('North Signal', artistIndex, [album]);
  assert.equal(search.typedIntent('North Signal', artistIndex), 'artist');
  assert.equal(artistQuery.intent, 'artist');
  assert.equal(artistQuery.rows.length, 2);
});

test('sparse fallback metadata enriches a local match without hiding separate releases', () => {
  const single = {track:'Hello', artist:'Adele', album:'25', duration:295, source:'album-catalog'};
  const deluxe = {track:'Hello', artist:'Adele', album:'25 (Deluxe Edition)', duration:297, catalogTrackId:'25:1:11'};
  const metadata = {title:'Hello', artist:'Adele', listing:'https://musicbrainz.org/recording/example'};
  const rows = search.rank('Adele Hello', [[single, deluxe], [metadata]], 30);
  assert.equal(rows.length, 2);
  assert.equal(rows[0].album, '25');
  assert.ok(rows.some(row => row.album === '25 (Deluxe Edition)' && row.duration === 297));
  assert.ok(rows[0].listing);
});

test('ranking is Unicode-normalized, stable for ties, and retains provider IDs', () => {
  const first = {id:'abcdefghijk', ytId:'abcdefghijk', sourceId:'abcdefghijk', provider:'youtube_music',
    track:'Beyoncé', artist:'CUFF IT', album:'Renaissance'};
  const second = {id:'second', track:'Beyonce', artist:'CUFF IT', album:'Renaissance'};
  assert.equal(search.normalize('Beyoncé — CUFF IT'), 'beyonce cuff it');
  const rows = search.rank('Beyonce Cuff It', [[first, second]], 1);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].id, 'abcdefghijk');
  assert.equal(rows[0].ytId, 'abcdefghijk');
  assert.equal(rows[0].sourceId, 'abcdefghijk');
  assert.equal(rows[0].provider, 'youtube_music');
  assert.equal(search.selectedProviderId(rows[0]), 'abcdefghijk');
});

test('provider source selection accepts only valid YouTube Music IDs', () => {
  const malformed = {provider:'youtube_music', sourceId:'bad', ytId:'valid_id_12', id:'abcdefghijk'};
  assert.equal(search.selectedProviderId(malformed), 'valid_id_12');
  assert.equal(search.selectedProviderId({...malformed, ytId:'bad'}), 'abcdefghijk');
  assert.equal(search.selectedProviderId({...malformed, provider:'catalog'}), '');
  assert.equal(search.selectedProviderId({...malformed, sourceId:'bad', ytId:'bad', id:'bad'}), '');
});

test('confident provider rows win; local candidates remain the fallback when provider results are weak', () => {
  const provider = {id:'abcdefghijk', sourceId:'abcdefghijk', provider:'youtube_music',
    track:'Low Orbit', artist:'North Signal', album:'Night Transit', duration:183};
  const weak = {track:'Orbit', artist:'Someone Else'};
  assert.deepEqual(search.confidentProviderResults('North Signal Low Orbit', [provider]), [provider]);
  assert.deepEqual(search.confidentProviderResults('North Signal Low Orbit', [weak]), []);
  assert.equal(search.isConfident('North Signal Low Orbit', [weak]), false);
});
