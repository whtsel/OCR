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
  const artworkHosts = new Set(['image.tmdb.org', 'i.ytimg.com', 'img.youtube.com',
    'cdn-images.dzcdn.net', 'is1-ssl.mzstatic.com', 'lh3.googleusercontent.com',
    'yt3.ggpht.com', 'yt3.googleusercontent.com']);
  function safeArtwork(value) {
    const source = String(value || '').trim();
    if (!source || /[\u0000-\u001f\u007f]/.test(source) || source.includes('\\')) return '';
    if (source.startsWith('/')) {
      if (source.startsWith('//')) return '';
      try {
        const origin = typeof location === 'undefined' ? 'https://blackbox.invalid' : location.origin;
        const url = new URL(source, origin);
        return url.origin === origin ? `${url.pathname}${url.search}` : '';
      } catch { return ''; }
    }
    try {
      const url = new URL(source);
      if (url.protocol !== 'https:' || !artworkHosts.has(url.hostname) || url.port || url.username || url.password) return '';
      return `/api/cover?url=${encodeURIComponent(url.href)}`;
    } catch { return ''; }
  }
  function artworkCandidates(row) {
    const sourceId = selectedProviderId(row);
    const values = [row?.thumbnail, row?.artwork,
      sourceId ? `https://i.ytimg.com/vi/${sourceId}/hqdefault.jpg` : '',
      sourceId ? `https://img.youtube.com/vi/${sourceId}/hqdefault.jpg` : ''];
    return [...new Set(values.map(safeArtwork).filter(Boolean))];
  }
  const artworkFor = row => artworkCandidates(row)[0] || '';

  function decorateSearchResultCards(rows, root) {
    const target = root || (typeof document === 'undefined' ? null : document.querySelector('#musicTorrGrid'));
    if (!target?.querySelectorAll) return;
    const cards = [...target.querySelectorAll('.music-result-v47')];
    cards.forEach((card, index) => {
      const row = rows?.[index] || {};
      const genre = card.querySelector('.music-search-genre-v52');
      if (genre) {
        genre.textContent = String(row.genre || '').trim();
        genre.hidden = !genre.textContent;
      }
      const art = card.querySelector('.music-result-art-v47');
      if (!art) return;
      const sources = artworkCandidates(row);
      let image = art.querySelector('img');
      const showFallback = () => {
        if (art.querySelector('[data-music-artwork-fallback]')) return;
        const fallback = document.createElement('div');
        fallback.className = 'music-result-art-fallback-v80';
        fallback.dataset.musicArtworkFallback = 'true';
        fallback.setAttribute('aria-hidden', 'true');
        const mark = document.createElement('span'); mark.textContent = '♫';
        const title = document.createElement('strong'); title.textContent = String(row.title || row.track || 'Music');
        const artist = document.createElement('small'); artist.textContent = String(row.artist || row.channel || '');
        fallback.append(mark, title, artist); art.prepend(fallback);
      };
      if (!sources.length) { image?.remove(); showFallback(); return; }
      if (!image) {
        image = document.createElement('img'); image.alt = ''; image.loading = 'lazy'; art.prepend(image);
      }
      let next = 0;
      image.onerror = () => {
        if (next < sources.length) image.src = sources[next++];
        else { image.remove(); showFallback(); }
      };
      if (image.getAttribute('src') !== sources[0]) image.src = sources[0];
      next = 1;
    });
  }

  function tokenQuality(queryToken, fieldWords) {
    let best = 0;
    for (const fieldWord of fieldWords) {
      if (fieldWord === queryToken) best = 1;
      else if (queryToken.length >= 3 && fieldWord.startsWith(queryToken)) best = Math.max(best, 0.82);
    }
    return best;
  }

  function score(query, row) {
    const q = normalize(query);
    const queryWords = words(q);
    const empty = {score:-100, coverage:0, strongMatches:0, titleMatches:0, artistMatches:0};
    if (!q || !queryWords.length || !row || typeof row !== 'object') return {...empty, score:0};
    const title = normalize(row.track || row.title);
    const artist = normalize(row.artist || row.channel);
    if (!title) return empty;
    const titleWords = words(title), artistWords = words(artist);
    let value = 0, matched = 0, titleMatches = 0, artistMatches = 0;
    for (const word of queryWords) {
      const t = tokenQuality(word, titleWords), a = tokenQuality(word, artistWords);
      const useTitle = t >= a, quality = Math.max(t, a);
      if (quality > 0) {
        matched++;
        value += quality * (useTitle ? 20 : 16);
        if (useTitle) titleMatches++;
        else artistMatches++;
      } else value -= 3;
    }
    if (title === q) value += 45;
    else if (title.startsWith(q)) value += 24;
    else if (title.includes(q)) value += 12;
    if (artist && artist === q) value += 44;
    else if (artist && artist.startsWith(q)) value += 22;
    else if (artist && artist.includes(q)) value += 11;
    if (titleMatches && artistMatches) value += 10;
    if (matched === queryWords.length) value += 10;
    if (seconds(row.duration)) value += 1;
    return {score:value, coverage:matched / queryWords.length,
      strongMatches:titleMatches + artistMatches, titleMatches, artistMatches};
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
    const queryWords = words(query);
    if (!queryWords.length) return false;
    return (rows || []).some(row => {
      const result = score(query, row);
      if (result.coverage < 1) return false;
      if (queryWords.length > 1 && (result.score < 25 || result.strongMatches < queryWords.length)) return false;
      return result.score >= (queryWords.length === 1 ? 10 : 25);
    });
  }

  function confidentResults(query, rows, limit = 30) {
    const ranked = rank(query, [Array.isArray(rows) ? rows : []], 60);
    return ranked.filter(row => isConfident(query, [row])).slice(0, Math.max(1, Math.min(60, Number(limit) || 30)));
  }

  function confidentProviderResults(query, rows, limit = 30) {
    return confidentResults(query, Array.isArray(rows) ? rows : [], limit)
      .filter(row => !!selectedProviderId(row));
  }

  // The provider already ranked these Songs results and may have corrected a typo.
  // Keep every valid provider hit; use local field matching to sort, never to erase it.
  function providerResults(query, rows, limit = 30) {
    const valid = (Array.isArray(rows) ? rows : []).filter(row =>
      !!selectedProviderId(row) && !!text(row.track || row.title) && !!text(row.artist || row.channel));
    const ranked = valid.map((row, index) => ({row, index, ...score(query, row)}))
      .sort((a, b) => b.score - a.score || a.index - b.index);
    const seen = new Set(), result = [];
    const maximum = Math.max(1, Math.min(60, Number(limit) || 30));
    for (const entry of ranked) {
      const id = selectedProviderId(entry.row);
      if (!id || seen.has(id)) continue;
      seen.add(id);
      result.push(entry.row);
      if (result.length >= maximum) break;
    }
    return result;
  }

  const api = Object.freeze({normalize, score, rank, isConfident, confidentResults,
    confidentProviderResults, providerResults, selectedProviderId, safeArtwork, artworkCandidates,
    artworkFor, decorateSearchResultCards});
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  if (typeof window !== 'undefined') window.bbxAndroidMusicSearch = api;
})();
