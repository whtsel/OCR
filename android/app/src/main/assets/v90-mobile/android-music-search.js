/* Field-aware search helpers for the bundled v90 Music screen. */
(() => {
  'use strict';

  const normalize = value => String(value ?? '').normalize('NFKD').toLowerCase()
    .replace(/\p{M}/gu, '').replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
  const words = value => [...new Set(normalize(value).split(' ').filter(Boolean))];
  const text = value => String(value ?? '').trim();
  const seconds = value => {
    const n = Number(value);
    return Number.isFinite(n) && n > 0 && n <= 1800 ? Math.round(n) : 0;
  };

  function tokenQuality(queryToken, fieldWords) {
    let best = 0;
    for (const fieldWord of fieldWords) {
      if (fieldWord === queryToken) best = 1;
      else if (queryToken.length >= 3 && fieldWord.startsWith(queryToken)) best = Math.max(best, 0.72);
      else if (fieldWord.length >= 4 && queryToken.startsWith(fieldWord)) best = Math.max(best, 0.55);
      else if (queryToken.length >= 4 && fieldWord.includes(queryToken)) best = Math.max(best, 0.42);
    }
    return best;
  }

  function score(query, row) {
    const q = normalize(query);
    const queryWords = words(q);
    if (!q || !queryWords.length || !row || typeof row !== 'object') return {score:0, coverage:0};
    const title = normalize(row.track || row.title);
    const artist = normalize(row.artist || row.channel);
    const album = normalize(row.album);
    if (!title) return {score:-100, coverage:0};
    const titleWords = words(title), artistWords = words(artist), albumWords = words(album);
    let value = 0, matched = 0, titleHits = 0, artistHits = 0;
    for (const word of queryWords) {
      const t = tokenQuality(word, titleWords), a = tokenQuality(word, artistWords), b = tokenQuality(word, albumWords);
      const best = Math.max(t * 14, a * 11, b * 8);
      if (best > 0) {
        value += best; matched++;
        if (t > 0) titleHits++;
        if (a > 0) artistHits++;
      } else value -= 3;
    }
    if (title === q) value += 55;
    else if (title.startsWith(q)) value += 25;
    else if (title.includes(q)) value += 14;
    if (artist && artist === q) value += 44;
    else if (artist && artist.startsWith(q)) value += 22;
    else if (artist && artist.includes(q)) value += 11;
    if (album && album === q) value += 42;
    else if (album && album.startsWith(q)) value += 21;
    else if (album && album.includes(q)) value += 10;
    if (titleHits && artistHits) value += 12;
    if (matched === queryWords.length) value += 12;
    if (album) value += 2;
    if (seconds(row.duration)) value += 1;
    return {score:value, coverage:matched / queryWords.length};
  }

  function selectedProviderId(row) {
    if (row?.provider !== 'youtube_music') return '';
    return [row.sourceId, row.ytId, row.id].map(value => String(value || ''))
      .find(value => /^[A-Za-z0-9_-]{11}$/.test(value)) || '';
  }

  function rowKey(row) {
    return [normalize(row.track || row.title), normalize(row.artist || row.channel),
      normalize(row.album), seconds(row.duration)].join('|');
  }

  function baseKey(row) {
    return [normalize(row.track || row.title), normalize(row.artist || row.channel)].join('|');
  }

  function richer(primary, extra) {
    const result = {...extra, ...primary};
    for (const key of ['id','ytId','sourceId','album','albumId','duration','artwork','thumbnail',
      'catalogTrackId','trackNumber','discNumber','explicit','genre','source','listing']) {
      if (result[key] == null || result[key] === '' || result[key] === 0) {
        if (extra[key] != null && extra[key] !== '' && extra[key] !== 0) result[key] = extra[key];
      }
    }
    return result;
  }

  function mergeRows(groups) {
    const rows = [], byBase = new Map();
    for (const group of groups || []) {
      if (!Array.isArray(group)) continue;
      for (const candidate of group) {
        if (!candidate || typeof candidate !== 'object' || !text(candidate.track || candidate.title)) continue;
        const row = {...candidate};
        const base = baseKey(row), key = rowKey(row);
        if (!base.replace(/\|/g, '')) continue;
        const candidates = byBase.get(base) || [];
        let match = rows.findIndex(entry => rowKey(entry) === key);
        if (match < 0) {
          const release = normalize(row.album);
          match = candidates.find(index => {
            const previous = rows[index], previousRelease = normalize(previous.album);
            if (release && previousRelease) return release === previousRelease
              && (!seconds(row.duration) || !seconds(previous.duration) || Math.abs(seconds(row.duration) - seconds(previous.duration)) <= 2);
            // A sparse catalogue result should enrich an existing song, not create a duplicate.
            return !release || !previousRelease;
          }) ?? -1;
        }
        if (match >= 0) {
          rows[match] = richer(rows[match], row);
          continue;
        }
        const index = rows.push(row) - 1;
        candidates.push(index); byBase.set(base, candidates);
      }
    }
    return rows;
  }

  function rank(query, groups, limit = 30) {
    const batches = Array.isArray(groups) && (groups.length === 0 || Array.isArray(groups[0])) ? groups : [groups];
    return mergeRows(batches).map((row, index) => ({row, index, ...score(query, row)}))
      .sort((a, b) => b.score - a.score || a.index - b.index)
      .slice(0, Math.max(1, Math.min(60, Number(limit) || 30))).map(entry => entry.row);
  }

  function isConfident(query, rows) {
    return (rows || []).some(row => {
      const result = score(query, row);
      return result.score >= 50 && result.coverage >= 0.7;
    });
  }

  function confidentProviderResults(query, rows, limit = 30) {
    const ranked = rank(query, [Array.isArray(rows) ? rows : []], limit);
    return isConfident(query, ranked) ? ranked : [];
  }

  function typedIntent(query, index) {
    const q = normalize(query);
    if (!q) return '';
    const exactAlbum = (index?.albums || []).some(album => {
      const title = normalize(album?.title), artist = normalize(album?.artist);
      return title === q || (artist && normalize(`${album?.artist || ''} ${album?.title || ''}`) === q);
    });
    if (exactAlbum) return 'album';
    return (index?.artists || []).some(artist => normalize(artist?.name) === q) ? 'artist' : '';
  }

  function albumTracks(album) {
    const id = text(album?.id || album?.albumId), title = text(album?.title), artist = text(album?.artist);
    if (!id || !title || !Array.isArray(album?.rawTracks)) return [];
    return album.rawTracks.map((raw, index) => {
      if (!Array.isArray(raw) || !text(raw[0])) return null;
      const number = Number(raw[3]) || index + 1, disc = Number(raw[4]) || 1;
      return {catalogTrackId:`${id}:${disc}:${number}`, title:text(raw[0]), track:text(raw[0]),
        artist:text(raw[1]) || artist, album:title, albumId:id, artwork:text(album.artwork),
        thumbnail:text(album.artwork), duration:seconds(raw[2]), trackNumber:number, discNumber:disc,
        explicit:raw[5] === true || raw[5] === 1, genre:text(album.genre), source:'album-catalog'};
    }).filter(Boolean);
  }

  function expandTypedResults(query, index, artistAlbums = [], limit = 30) {
    const q = normalize(query), songs = (index?.songs || []).map(item => item?.track || item)
      .filter(row => row && typeof row === 'object');
    const exactAlbums = (index?.albums || []).filter(album => {
      const title = normalize(album?.title), artist = normalize(album?.artist);
      return title === q || (artist && normalize(`${album?.artist || ''} ${album?.title || ''}`) === q);
    });
    const artistHit = artistAlbums.length > 0 || (index?.artists || []).some(artist => normalize(artist?.name) === q);
    const albums = [...exactAlbums, ...(artistHit ? artistAlbums : [])];
    const uniqueAlbums = [...new Map(albums.filter(Boolean).map(album => [String(album.id || album.albumId), album])).values()];
    const tracks = uniqueAlbums.flatMap(albumTracks).slice(0, Math.max(1, Math.min(60, Number(limit) || 30)));
    const intent = tracks.length ? typedIntent(query, index) || (artistAlbums.length ? 'artist' : '') : '';
    return {intent, rows:rank(query, [tracks, songs], limit)};
  }

  const api = Object.freeze({normalize, score, rank, isConfident, confidentProviderResults,
    selectedProviderId, typedIntent, albumTracks, expandTypedResults});
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  if (typeof window !== 'undefined') window.bbxAndroidMusicSearch = api;
})();
