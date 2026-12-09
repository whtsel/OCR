/* v90's native Music discovery views, backed by the save-first Android library. */
(() => {
  'use strict';
  const bridge = window.OfflineMusic;
  if (!bridge) return;
  const id = value => document.getElementById(value);
  const doc = document.documentElement;
  const views = new Set(['music', 'musicGenre', 'musicDetail']);
  const norm = value => musicTextNorm(value || '');
  const clean = (value, max = 240) => String(value || '').replace(/[\u0000-\u001f\u007f]/g, ' ').trim().slice(0, max);
  const count = n => `${n} ${n === 1 ? 'song' : 'songs'}`;
  const libraryPageSize = 40;
  let page = 'collection', selecting = false, visibleLimit = libraryPageSize, editingPlaylistId = '';
  let data = {tracks: [], paused: false}, byRef = new Map(), byKey = new Map(), last = '', lastPlayer = '';
  const chosen = new Map();

  function node(tag, classes, label) {
    const n = document.createElement(tag);
    if (classes) n.className = classes;
    if (label) n.textContent = label;
    return n;
  }
  function button(text, action, classes = 'om-link', label = '') {
    const b = node('button', classes, text);
    b.type = 'button'; b.onclick = action;
    if (label) b.setAttribute('aria-label', label);
    return b;
  }

  function recording(item) {
    if (!item) return null;
    const title = clean(item.track || item.title), artist = clean(item.artist || item.channel), album = clean(item.album);
    if (!title || !artist) return null;
    const duration = Math.round(Number(item.duration));
    const seconds = duration > 0 && duration <= 1800 ? duration : 0;
    const albumId = clean(item.albumId, 100);
    const full = albumId ? musicAlbumCatalogV63?.byId.get(albumId) : null;
    const source = window.bbxAndroidMusicSearch?.selectedProviderId(item) || '';
    const ref = clean(item.ref, 630) || (item.catalogTrackId ? `album:${item.catalogTrackId}` : source ? `youtube:${source}`
      : item.id && album ? `pick:${item.id}` : JSON.stringify([title, artist, album, seconds, item.explicit === true]));
    return {ref:clean(ref, 630), title, artist, album, albumId, seconds, source,
      savedKey:clean(item.offlineSavedKey, 64),
      albumArtist:clean(full?.artist || artist), art:clean(item.artwork || item.thumbnail, 400),
      disc:item.discNumber || 1, number:item.trackNumber || 0,
      total:full?.rawTracks.length || item._offlineAlbumSize || (norm(album) === norm(title) ? 1 : 0)};
  }

  const saved = () => data.tracks.filter(track => track.state === 'saved');
  const isSaved = track => track?.state === 'saved';
  let lastSearchMode = '';
  function updateSearchMode() {
    const online = data.connected !== false, mode = online ? 'online' : 'offline';
    if (mode === lastSearchMode) return;
    lastSearchMode = mode;
    const heroCopy = document.querySelector('#viewMusic .music-hero-content > p');
    if (heroCopy) heroCopy.textContent = online
      ? 'Online: search YouTube Music for current songs and artists. Download any result to save it for offline listening.'
      : 'Offline: search songs already saved on this device. Connect to search YouTube Music for more.';
    const input = id('musicQuery');
    if (input) input.placeholder = online ? 'Search YouTube Music songs or artists' : 'Search saved downloads';
    const meta = document.querySelector('#viewMusic .music-hero-meta-v47');
    if (meta) {
      const note = online ? 'Online · YouTube Music source' : 'Offline · saved downloads only';
      const savedNote = online ? 'Download songs to keep them offline' : `${count(saved().length)} searchable on this device`;
      meta.replaceChildren(node('span', '', note), node('span', '', savedNote));
      meta.dataset.searchMode = mode;
    }
  }
  const batchOf = (group, key) => {
    if (!group.has(key)) group.set(key, []);
    return group.get(key);
  };
  const play = (action, value = '') => bridge.playback(action, String(value));
  function playList(tracks) {
    const keys = tracks.filter(isSaved).map(track => track.key);
    if (keys.length) play('playlist', JSON.stringify(keys));
    else toast('Nothing saved in this selection yet.');
  }

  function updateLibrary(raw) {
    const response = JSON.parse(raw);
    if (response.error) { toast(response.error); return false; }
    if (!Array.isArray(response.tracks)) return false;
    const wasOnline = data.connected !== false;
    data = response; last = raw;
    byRef = new Map(data.tracks.map(track => [track.ref, track]));
    byKey = new Map(data.tracks.map(track => [track.key, track]));
    for (const ref of chosen.keys()) if (byRef.has(ref)) chosen.delete(ref);
    updateSearchMode();
    render();
    if (wasOnline !== (data.connected !== false) && page === 'find') {
      const input = id('musicQuery'), query = input?.value.trim() || '';
      if (query.length >= 2) setTimeout(() => {
        if (page !== 'find' || input.value.trim() !== query) return;
        if (!id('musicSearchPane').hidden && typeof searchMusic === 'function') searchMusic(query, 'audio');
        else input.dispatchEvent(new Event('input', {bubbles:true}));
      }, 0);
    }
    return true;
  }
  function command(action, value = '') {
    try { return updateLibrary(bridge.queue(action, value)); }
    catch { toast('Could not update your download list.'); return false; }
  }
  function enqueue(tracks, label = '') {
    const additions = [...new Map(tracks.filter(track => track && !byRef.has(track.ref)).map(track => [track.ref, track])).values()];
    if (!additions.length) { toast('Already saved or listed in Downloads.'); return false; }
    if (data.available === false) { toast('The music helper is not available on this device.'); return false; }
    if (!command('enqueue', JSON.stringify({tracks:additions,label}))) return false;
    toast(`${count(additions.length)} added to Downloads`);
    return true;
  }
  function addTrack(track) {
    if (!track) return toast('This entry does not identify an exact recording.');
    if (!selecting) return enqueue([track]);
    if (chosen.has(track.ref)) chosen.delete(track.ref);
    else if (!byRef.has(track.ref)) {
      if (chosen.size >= 120) return toast('Select up to 120 songs at a time.');
      chosen.set(track.ref, track);
    }
    syncFind();
  }

  // Use the existing v90 renderers. Change where their actions go, not how they find music.
  showMusicSourcePopup = () => {};
  refreshMusicYoutubeState = async () => false;
  ensureMusicPlaybackReady = async () => false;
  warmMusicTrack = async () => '';
  warmMusicLiveSource = async () => null;
  proactivelyWarmMusicItems = () => {};
  proactivelyWarmMusicLanding = async () => [];
  ensureQueueLookahead = () => 0;
  queueMusicAutoDownload = () => {};
  restoreMusicPlaybackSession = () => {};
  persistMusicPlaybackSession = () => {};
  loadMusicDownloads = () => {};
  renderMusicDownloads = () => {};
  refreshMusicPlayingMarkers = () => {};
  primeMusicFrequencyAnalyser = () => {};
  const find = window.BbxOfflineFind;
  let findIndex;
  function findLocal(catalogue, query, limit) {
    if (!findIndex) findIndex = find.index(catalogue.albums, musicAlbumTracksV63,
      MUSIC_GENRES_V50.flatMap(genre => genre.results.map(track => ({...track, genre:genre.title}))));
    return findIndex(query, limit);
  }
  const providerCache = new Map(), providerPending = new Map(), providerErrors = new Map(), findSources = new Map();
  const providerCacheMs = 5 * 60_000;
  const queryKey = query => window.bbxAndroidMusicSearch?.normalize(clean(query, 130)) || norm(clean(query,130));
  const copyRows = rows => (Array.isArray(rows) ? rows : []).map(row => ({...row}));
  function trimMap(map, maximum = 48) {
    while (map.size > maximum) map.delete(map.keys().next().value);
  }
  async function liveMusicResults(query) {
    const text = clean(query, 130), matcher = window.bbxAndroidMusicSearch;
    if (text.length < 2) return [];
    if (!matcher?.providerResults) throw new Error('Music search did not load. Reload the app and try again.');
    if (typeof window.bbxAndroidRequest !== 'function')
      throw new Error('YouTube Music search is unavailable. Check your connection and try again.');
    const key = matcher.normalize(text);
    if (!key) return [];
    const cached = providerCache.get(key);
    if (cached && Date.now() - cached.at < providerCacheMs) return copyRows(cached.rows);
    if (cached) providerCache.delete(key);
    const failed = providerErrors.get(key);
    if (failed && Date.now() - failed.at < 5000) throw failed.error;
    if (failed) providerErrors.delete(key);
    let pending = providerPending.get(key);
    if (!pending) {
      pending = Promise.resolve().then(() => window.bbxAndroidRequest(
        `/api/mobile/music-search?q=${encodeURIComponent(text)}`)).then(({results = []}) => {
          const rows = copyRows(Array.isArray(results) ? results.slice(0,40) : []);
          providerErrors.delete(key);
          providerCache.set(key, {at:Date.now(), rows}); trimMap(providerCache);
          return rows;
        }).catch(error => {
          providerErrors.set(key, {at:Date.now(), error}); trimMap(providerErrors);
          throw error;
        }).finally(() => providerPending.delete(key));
      providerPending.set(key, pending); trimMap(providerPending);
    }
    return copyRows(await pending);
  }
  function rememberFindSource(query, result) {
    const key = queryKey(query);
    findSources.set(key, {source:result.source || 'catalogue', count:result.songs.length,
      artists:result.artists.map(item => item.name).filter(Boolean).slice(0,5)});
    trimMap(findSources);
  }
  async function searchMusicFind(query, limit = 30) {
    const text = clean(query, 130);
    const result = await find.searchForConnection(text, {
      connected:data.connected !== false,
      downloads:saved,
      provider:liveMusicResults,
      limit,
    });
    rememberFindSource(text, result);
    return result;
  }
  function showFindSource(query) {
    const status = findSources.get(queryKey(query));
    if (!status) return;
    const message = id('musicMsg'), meta = id('musicSearchMeta'), grid = id('musicTorrGrid');
    if (grid) grid.querySelectorAll('[data-offline-find-source]').forEach(item => item.remove());
    if (status.source === 'youtube_music') {
      if (message) message.textContent = status.count
        ? `${status.count} YouTube Music result${status.count === 1 ? '' : 's'} · download to save offline`
        : 'No YouTube Music matches. Try another song or artist.';
      if (meta) meta.textContent = status.artists.length ? `Artists: ${status.artists.join(', ')}` : 'Online source: YouTube Music';
      if (grid && status.count) {
        const note = node('div', 'music-provider-note-v63');
        note.dataset.offlineFindSource = 'youtube_music';
        note.append(node('strong', '', 'Live YouTube Music results'),
          node('span', '', 'Download a song to keep it offline. Track-level genres appear only when the source provides one.'));
        grid.prepend(note);
      }
    } else if (status.source === 'downloads') {
      if (message) message.textContent = status.count
        ? `${status.count} saved song${status.count === 1 ? '' : 's'} found · available offline`
        : 'No downloaded songs match. Connect to search YouTube Music.';
      if (meta) meta.textContent = status.count ? 'Saved on this device' : 'Offline search checks Downloads only';
      if (grid && status.count) {
        const note = node('div', 'music-provider-note-v63');
        note.dataset.offlineFindSource = 'downloads';
        note.append(node('strong', '', 'Saved downloads'),
          node('span', '', 'Offline search is limited to songs already saved on this device.'));
        grid.prepend(note);
      }
    }
  }
  musicCatalogSearchV63 = findLocal;
  getCachedMusicSearchResults = async query => (await searchMusicFind(query, 30)).songs.map(row => ({...row}));
  renderMusicProviderFallbackV63 = async query => {
    const result = await searchMusicFind(query, 24), rows = result.songs.slice(0,24);
    const grid = id('musicTorrGrid');
    if (grid) grid.className = 'music-results-v47';
    if (rows.length) renderMusicSearchResults(rows, 'audio', '');
    else grid?.replaceChildren(node('p', 'sub', result.source === 'downloads'
      ? 'No downloaded songs match. Connect to search YouTube Music.'
      : 'No YouTube Music matches. Try another song or artist.'));
    showFindSource(query);
    return rows;
  };
  loadMusicFeatured = ((original) => (...args) => {
    original(...args);
    if (id('musicSearchPane').hidden) id('musicMsg').textContent = '';
  })(loadMusicFeatured);
  playMusicList = (items, position) => {
    const target = recording(items?.[Math.max(0, position || 0)]);
    const row = target && byRef.get(target.ref);
    if (isSaved(row)) play('play', row.key);
    else toast('Not saved yet. Use the download button, then play from Collection.');
  };
  appendOneMusicTrackToQueue = item => {
    const track = recording(item);
    if (item?.offlineSavedKey) {
      const row = track && byRef.get(track.ref);
      if (isSaved(row) && row.key === item.offlineSavedKey) play('play', row.key);
      else toast('This recording is no longer saved on this device.');
      return;
    }
    addTrack(track);
  };
  const addControl = '.music-card-queue-v47,.music-card-add-v61,[data-track-add-v63],[data-detailqueue],[data-instant-action="add"]';
  function decorate(root, track) {
    if (!root || !track || !root.querySelector(addControl)) return;
    root._omTrack = track;
    root.dataset.omTrack = '';
    updateCard(root);
  }
  function updateCard(root) {
    const track = root._omTrack;
    if (!track) return;
    const add = root.querySelector(addControl);
    const playback = root.querySelector('[data-music-play-control]');
    const row = byRef.get(track.ref), isChosen = chosen.has(track.ref);
    const offlineSaved = !!track.savedKey && isSaved(row);
    const staleOfflineResult = !!track.savedKey && !offlineSaved;
    const action = offlineSaved ? 'Play' : track.source ? 'Download' : 'Queue';
    const label = selecting ? `Select ${track.title}` : `${action} ${track.title}`;
    if (playback) {
      playback.hidden = !isSaved(row);
      playback.setAttribute('aria-label', `Play ${track.title}`);
    }
    if (!add) return;
    root.dataset.omSelected = String(isChosen);
    root.dataset.omSaved = String(isSaved(row));
    add.dataset.omAdd = '';
    add.disabled = staleOfflineResult || !!row && !offlineSaved;
    add.setAttribute('aria-pressed', String(isChosen));
    add.textContent = offlineSaved ? '▶' : row?.state === 'saved' ? '✓' : row ? '·' : isChosen ? '✓' : selecting ? '+' : '↓';
    add.title = offlineSaved ? 'Play saved on this device' : staleOfflineResult ? 'This recording is no longer saved'
      : row ? row.state === 'saved' ? 'Saved on this device' : 'See Downloads' : label;
    add.setAttribute('aria-label', offlineSaved ? `Play ${track.title}` : row ? `${track.title}: ${add.title}` : label);
  }
  wireMusicWarmup = (root, item) => decorate(root, recording(item));
  renderMusicTrackRowsV63 = ((original) => (target, tracks, label) => {
    original(target, tracks, label);
    [...(target?.children || [])].forEach((root, index) => {
      const item = tracks[index];
      decorate(root, recording(item));
      const line = root.querySelector(':scope > div > span');
      const credits = find.credits(item);
      if (line && credits !== (item.artist || item.channel || ''))
        line.textContent = `${credits} · ${item.album} · ${musicDuration(item.duration)}`;
    });
  })(renderMusicTrackRowsV63);
  renderMusicSearchResults = ((original) => (tracks, type) => {
    const matcher = window.bbxAndroidMusicSearch;
    const rows = (Array.isArray(tracks) ? tracks : []).map(track => ({...track,
      thumbnail:matcher?.artworkFor?.(track) || track.thumbnail || track.artwork || '',
      genre:typeof track.genre === 'string' ? track.genre.trim() : '',
    }));
    original(rows, type, '');
    matcher?.decorateSearchResultCards?.(rows, id('musicTorrGrid'));
    [...(id('musicTorrGrid')?.querySelectorAll('.music-result-v47') || [])].forEach((card, index) => {
      const track = rows[index], line = card.querySelector('.music-result-artist-v47');
      decorate(card, recording(track));
      if (line && track?.album) line.textContent = `${track.artist || track.channel} · ${track.album}`;
    });
  })(renderMusicSearchResults);
  const albumCache = new WeakMap();
  function albumRows(album) {
    if (!album?.rawTracks) return [];
    if (!albumCache.has(album)) albumCache.set(album, musicAlbumTracksV63(album)
      .map(track => recording({...track, _offlineAlbumSize:album.rawTracks.length})).filter(Boolean));
    return albumCache.get(album);
  }
  function albumStatus(album) {
    const tracks = albumRows(album), listed = tracks.map(track => byRef.get(track.ref));
    return {total:tracks.length, saved:listed.filter(isSaved).length, missing:listed.filter(track => !track).length};
  }
  function albumLabel({total, saved, missing}) {
    if (missing) return missing === total ? 'Queue album' : 'Queue missing';
    return saved === total ? 'Album saved' : 'Listed in Downloads';
  }
  musicAlbumDownloadLabelV63 = album => albumLabel(albumStatus(album));
  function albumButton(control, album, instant = false) {
    const summary = albumStatus(album), label = albumLabel(summary);
    const name = `${label}: ${album.title}`;
    control.disabled = summary.missing === 0;
    control.textContent = instant ? summary.missing ? '↓' : summary.saved === summary.total ? '✓' : '·' : label;
    control.title = control.disabled ? name : `${name} · ${count(summary.missing)}`;
    control.setAttribute('aria-label', name);
  }
  refreshMusicAlbumJobUiV63 = album => {
    for (const control of document.querySelectorAll('[data-album-download-v63]')) {
      if (control.dataset.albumDownloadV63 === album.id) albumButton(control, album);
    }
  };
  downloadMusicAlbumV63 = async album => enqueue(albumRows(album), album.title);
  renderMusicAlbumDetailV63 = ((original) => (album, catalog) => {
    original(album, catalog);
    const root = id('musicTorrGrid').querySelector('.music-album-detail-v63');
    if (root) {
      root._omAlbum = album;
      const control = root.querySelector('[data-album-play-v63]');
      control.textContent = '▶ Play saved';
      control.onclick = () => playList(albumRows(album).map(track => byRef.get(track.ref)));
    }
    syncFind();
  })(renderMusicAlbumDetailV63);
  openMusicGenre = ((original) => key => {
    original(key);
    const genre = musicGenreRecord(key), root = id('musicGenrePage');
    if (!genre || !root) return;
    root.querySelector('[data-genre-status]').textContent = `${count(genre.results.length)} to explore`;
    root.querySelector('[data-genre-queue]').textContent = '↓ Queue all';
    root.querySelector('[data-genre-queue]').onclick = () => enqueue(genre.results.map(recording), genre.title);
    syncFind();
  })(openMusicGenre);
  // Suggestions share the queue actions used by submitted results, including one batch per album.
  document.addEventListener('click', event => {
    const add = event.target.closest('[data-instant-action="add"]');
    const row = add?.closest('[data-instant-row]');
    if (!row?._hit) return;
    event.preventDefault(); event.stopImmediatePropagation();
    if (row.dataset.kind === 'album') downloadMusicAlbumV63(row._hit).catch(() => toast('Could not queue this album.'));
    if (row.dataset.kind === 'song') {
      const item = row._hit.track;
      if (item?.offlineSavedKey) play('play', item.offlineSavedKey);
      else addTrack(recording(item));
    }
  }, true);

  const toolbar = node('div', 'om-select-tools');
  toolbar.id = 'om-select-tools';
  const chooseButton = button('Select songs', () => {
    selecting = !selecting;
    if (!selecting) chosen.clear();
    syncFind();
  }, 'secondary');
  const selectedCount = node('span', 'sub'); selectedCount.setAttribute('aria-live', 'polite');
  const queueChosen = button('Queue selection', () => {
    if (enqueue([...chosen.values()], 'Selected songs')) { selecting = false; chosen.clear(); show('downloads'); }
  }, 'primary');
  toolbar.append(chooseButton, selectedCount, queueChosen);
  id('musicGenreChips').before(toolbar);
  updateSearchMode();
  const genreTools = node('div', 'om-select-tools');
  const genreChoose = button('Select songs', () => chooseButton.click(), 'secondary');
  const genreQueue = button('Queue selection', () => queueChosen.click(), 'primary');
  genreTools.append(genreChoose, genreQueue);
  id('musicGenrePage').before(genreTools);
  function syncFind() {
    for (const b of [chooseButton, genreChoose]) b.textContent = selecting ? 'Cancel selection' : 'Select songs';
    selectedCount.textContent = selecting ? `${chosen.size} selected` : '';
    for (const b of [queueChosen, genreQueue]) {
      b.hidden = !selecting; b.disabled = !chosen.size; b.textContent = chosen.size ? `Queue ${count(chosen.size)}` : 'Queue selection';
    }
    document.querySelectorAll('[data-om-track]').forEach(updateCard);
    for (const root of document.querySelectorAll('#musicInstantV76 [data-instant-row]')) {
      if (root.dataset.kind === 'song') decorate(root, recording(root._hit?.track));
      else if (root.dataset.kind === 'album' && root._hit) albumButton(root.querySelector('[data-instant-action="add"]'), root._hit, true);
    }
    for (const control of id('musicTorrGrid').querySelectorAll('[data-album-download-v63]')) {
      const album = musicAlbumCatalogV63?.byId.get(control.dataset.albumDownloadV63);
      if (album) albumButton(control, album);
    }
    const detail = id('musicTorrGrid').querySelector('.music-album-detail-v63');
    if (detail?._omAlbum) {
      const summary = albumStatus(detail._omAlbum);
      detail.querySelector('[data-album-play-v63]').disabled = summary.saved === 0;
      detail.querySelector('[data-album-job-v63]').textContent = `${summary.saved} of ${summary.total} saved`;
    }
  }
  const instant = find.wire(id('musicQuery'), {
    search: query => searchMusicFind(query, 7),
    searching: () => data.connected === false ? 'Searching saved downloads on this device…' : 'Searching YouTube Music…',
    visible: () => state.view === 'music' && page === 'find',
    artwork: safeArtwork,
    activate: (kind, hit) => {
      if (kind === 'song') {
        if (hit.track?.offlineSavedKey) { play('play', hit.track.offlineSavedKey); return; }
        const track = recording(hit.track);
        if (track?.source) addTrack(track);
        else playMusicList([hit.track], 0);
      } else {
        const query = kind === 'artist' ? hit.name : `${hit.title} ${hit.artist}`;
        id('musicQuery').value = query;
        searchMusic(query, 'audio');
      }
    },
    render: syncFind,
  });
  const originalSearchMusic = searchMusic;
  let submitFindSequence = 0;
  searchMusic = async (...args) => {
    instant.close();
    const input = id('musicQuery'), query = clean(args[0] || input?.value, 130);
    if (query.length < 2) return originalSearchMusic(...args);
    const ticket = ++submitFindSequence, current = () => ticket === submitFindSequence
      && queryKey(input?.value) === queryKey(query);
    const pane = id('musicSearchPane'), home = id('musicRows'), message = id('musicMsg');
    const meta = id('musicSearchMeta'), go = id('musicGo'), clear = id('musicClear');
    const oldLabel = go?.textContent;
    if (pane) pane.hidden = false;
    if (home) home.hidden = true;
    if (clear) clear.hidden = false;
    musicSearchSkeleton();
    if (message) message.textContent = 'Searching YouTube Music…';
    if (meta) meta.textContent = '';
    if (go) { go.disabled = true; go.textContent = 'Searching…'; setMusicElementLoading(go, true, 'Searching'); }
    try {
      const result = await searchMusicFind(query, 30);
      if (!current()) return result.songs;
      const grid = id('musicTorrGrid');
      if (result.source === 'youtube_music' || result.source === 'downloads') {
        if (grid) grid.className = 'music-results-v47';
        renderMusicSearchResults(result.songs, 'audio', '');
      } else {
        const catalogue = musicAlbumCatalogV63 || await loadMusicAlbumCatalogV63();
        if (!current()) return result.songs;
        musicSearchStateV63 = result;
        renderMusicStructuredSearchV63(result, catalogue);
      }
      if (current()) showFindSource(query);
      return result.songs;
    } catch (error) {
      if (!current()) return [];
      const reason = friendlyMusicError(error?.message || error);
      if (meta) meta.textContent = 'Could not load';
      if (message) message.textContent = reason;
      const grid = id('musicTorrGrid');
      if (grid) grid.innerHTML = `<div class="music-library-empty-v47" style="min-height:220px"><span>!</span><strong>Search could not finish</strong><small>${esc(reason)}</small></div>`;
      return [];
    } finally {
      if (ticket === submitFindSequence && go) { setMusicElementLoading(go, false); go.disabled = false; go.textContent = oldLabel || 'Search'; }
    }
  };
  id('musicClear').addEventListener('click', instant.close);

  const artwork = track => {
    if (norm(track?.title) === 'kwaku the traveller' && norm(track?.artist) === 'black sherif') return '/offline-music/kwaku.svg';
    if (norm(track?.title) === 'espresso' && norm(track?.artist) === 'sabrina carpenter') return '/offline-music/espresso.svg';
    return safeArtwork(track?.art || '') || '/offline-music/mix.svg';
  };
  function setImage(img, src) {
    if (img.dataset.omArt === src) return;
    img.dataset.omArt = src;
    img.onerror = () => { img.onerror = null; img.src = '/offline-music/mix.svg'; };
    img.src = src;
  }
  function card(track, subtitle, controls, feature = false, coverTracks = null) {
    const row = node('article', feature ? 'om-mix' : 'om-row');
    const covers = Array.isArray(coverTracks) ? [...new Set(coverTracks.map(artwork)
      .filter(src => src && src !== '/offline-music/mix.svg'))].slice(0, 4) : [];
    let image;
    if (covers.length) {
      image = node('div', 'om-cover om-playlist-cover');
      image.dataset.count = String(covers.length);
      image.setAttribute('aria-hidden', 'true');
      for (const src of covers) {
        const tile = node('img'); tile.alt = ''; tile.loading = 'lazy'; setImage(tile, src); image.append(tile);
      }
    } else {
      image = node('img', 'om-cover'); image.alt = ''; image.loading = 'lazy';
      setImage(image, artwork(track));
    }
    const copy = node('div', 'om-copy'); copy.append(node('h3', '', track.title), node('p', feature ? '' : 'om-status', subtitle));
    row.append(image, copy);
    if (controls.length) { const buttons = node('div', 'om-controls'); buttons.append(...controls); row.append(buttons); }
    return row;
  }
  function empty(heading, description, link = false) {
    const row = node('div', 'om-empty'); row.append(node('strong', '', heading), node('p', '', description));
    if (link) row.append(button('Find songs', () => show('find')));
    return row;
  }
  function playlistCard(list) {
    const rows = [...new Set(Array.isArray(list.keys) ? list.keys : [])].map(key => byKey.get(key)).filter(isSaved);
    const playButton = button('▶', () => playList(rows), 'om-round', `Play ${list.name}`);
    playButton.disabled = !rows.length; playButton.dataset.omPlaylistPlay = list.id;
    const editButton = button('Edit', () => openPlaylistEditor(list), 'om-link', `Edit playlist ${list.name}`);
    editButton.dataset.omPlaylistEdit = list.id;
    const removeButton = button('✕', () => {
      confirmRemoval(`Remove “${list.name}”?`, 'Saved songs stay on this device.', () => command('playlist-remove', list.id));
    }, 'om-round', `Remove playlist ${list.name}`);
    removeButton.dataset.omPlaylistRemove = list.id;
    const result = card({title:list.name}, `${count(rows.length)} saved`, [playButton, editButton, removeButton], true, rows);
    result.dataset.omPlaylistId = list.id;
    result.dataset.omTrackKeys = JSON.stringify(rows.map(track => track.key));
    return result;
  }
  function shuffled(tracks) {
    const rows = tracks.filter(isSaved).slice();
    for (let index = rows.length - 1; index > 0; index--) {
      const swap = Math.floor(Math.random() * (index + 1));
      [rows[index], rows[swap]] = [rows[swap], rows[index]];
    }
    return rows;
  }
  function renderCollection() {
    const songs = saved(), releases = new Map(), singles = [];
    const shuffle = id('om-collection-shuffle');
    shuffle.disabled = !songs.length;
    shuffle.dataset.omTrackKeys = JSON.stringify(songs.map(track => track.key));
    shuffle.onclick = () => playList(shuffled(saved()));
    id('om-collection-count').textContent = songs.length
      ? `${count(songs.length)} available offline` : 'Save songs to see your albums and singles here.';
    for (const track of songs) {
      const single = !track.album || track.total === 1 || norm(track.album) === norm(track.title);
      if (single) singles.push(track);
      else batchOf(releases, track.albumId || JSON.stringify([track.albumArtist, track.album])).push(track);
    }
    const cards = [];
    for (const group of [...releases.values()].slice(0, visibleLimit)) {
      const sorted = group.sort((a,b) => a.disc - b.disc || a.number - b.number);
      const track = sorted[0], knownTotal = track.total >= sorted.length ? `${sorted.length} of ${track.total} saved` : `${sorted.length} saved`;
      const play = button('Play saved', () => playList(sorted), 'om-link', `Play saved from ${track.album}`);
      play.dataset.omReleasePlay = 'album';
      const release = card({...track, title:track.album}, `${track.albumArtist} · ${knownTotal}`, [play], true, sorted);
      release.classList.add('om-release');
      release.dataset.omReleaseAlbum = track.album;
      release.dataset.omTrackKeys = JSON.stringify(sorted.map(row => row.key));
      cards.push(release);
    }
    for (const track of singles.slice(0, visibleLimit)) {
      const play = button('Play saved', () => playList([track]), 'om-link', `Play saved single ${track.title}`);
      play.dataset.omReleasePlay = 'single';
      const single = card(track, `Single · ${track.artist}`, [play], true, [track]);
      single.classList.add('om-release', 'om-single');
      single.dataset.omReleaseSingle = track.key;
      single.dataset.omTrackKeys = JSON.stringify([track.key]);
      cards.push(single);
    }
    const more = id('om-releases-more');
    more.hidden = releases.size + singles.length <= visibleLimit;
    more.onclick = () => { visibleLimit += libraryPageSize; renderCollection(); };
    id('om-releases').replaceChildren(...(cards.length ? cards
      : [empty('No saved music yet', 'Download songs from Find to see albums and singles here.', true)]));
  }

  const jobStatus = {working:'Preparing recording…', offline:'Waiting for internet',
    paused:'Paused', queued:'Queued', retrying:'Waiting to retry…', cooldown:'Waiting for the provider cooldown'};
  const failures = { metadata:'Recording details missing in the catalogue', exact:'Exact recording not verified',
    'no-source':'No matching source found', 'source-gone':'Selected source was removed',
    'source-unavailable':'Source unavailable', 'incomplete-source':'Selected source did not report complete audio',
    signin:'Provider requires sign-in', refused:'Provider refused this recording',
    'lookup-timeout':'Recording lookup timed out', 'lookup-io':'Provider lookup interrupted',
    'transfer-timeout':'Audio transfer timed out', 'transfer-idle':'Audio transfer stopped receiving data', 'transfer-io':'Audio transfer interrupted',
    'finalize-timeout':'Finishing audio timed out', finalize:'Could not finish the audio file',
    'setup-timeout':'Audio helper took too long to start', setup:'Could not start the audio helper', size:'Recording is above the download size limit',
    network:'Request interrupted', limited:'Provider rate limited this request', storage:'Could not save · check storage',
    incomplete:'Download could not be saved', missing:'Saved file missing', helper:'Download didn’t finish' };
  const progressRows = new Map();
  let lastProgress = '';
  const size = bytes => bytes >= 1048576 ? `${(bytes / 1048576).toFixed(1)} MB`
    : bytes >= 1024 ? `${Math.floor(bytes / 1024)} KB` : `${bytes} B`;
  const phaseLabel = {preparing:'Preparing recording…', searching:'Finding recording…', refreshing:'Searching again for this recording…', opening:'Opening source…',
    downloading:'Downloading', finishing:'Finishing audio…'};
  const retryLabel = track => track.retry ? ` · Retry ${track.retry} of ${track.retryLimit}` : '';
  function progressRing(track, row) {
    const wrap = node('div', 'om-progress is-indeterminate');
    wrap.setAttribute('role', 'progressbar');
    wrap.setAttribute('aria-label', `Download progress for ${track.title}`);
    wrap.setAttribute('aria-valuetext', phaseLabel.preparing);
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 44 44');
    svg.setAttribute('aria-hidden', 'true');
    for (const style of ['om-progress-track', 'om-progress-arc']) {
      const circle = document.createElementNS(svg.namespaceURI, 'circle');
      circle.setAttribute('class', style);
      circle.setAttribute('cx', '22'); circle.setAttribute('cy', '22'); circle.setAttribute('r', '18');
      circle.setAttribute('pathLength', '100');
      svg.append(circle);
    }
    const number = node('span', 'om-progress-number');
    number.setAttribute('aria-hidden', 'true');
    wrap.append(svg, number);
    progressRows.set(track.key, {wrap, number, status:row.querySelector('.om-status'), retry:retryLabel(track)});
    row.append(wrap);
  }
  function syncProgress() {
    if (!progressRows.size) return;
    const raw = bridge.progress();
    if (raw === lastProgress) return;
    const jobs = JSON.parse(raw);
    lastProgress = raw;
    for (const [key, {wrap, number, status, retry}] of progressRows) {
      const job = jobs[key];
      if (!job) continue;
      const known = job.total > 0 && job.received >= 0 && job.received <= job.total;
      const percent = known ? Math.floor(job.received / job.total * 100) : null;
      const label = (phaseLabel[job.phase] || phaseLabel.preparing) + retry;
      const received = job.received > 0 && job.phase === 'downloading';
      status.textContent = received ? `${label} · ${size(job.received)}${known ? ` / ${size(job.total)}` : ''}` : label;
      wrap.classList.toggle('is-indeterminate', !known);
      if (known) {
        wrap.style.setProperty('--om-download-offset', String(100 - percent));
        wrap.setAttribute('aria-valuenow', percent);
        number.textContent = `${percent}%`;
      } else {
        wrap.removeAttribute('aria-valuenow');
        number.textContent = '';
      }
      wrap.setAttribute('aria-valuetext', known ? `${label}, ${percent}% of transfer` : status.textContent);
    }
  }

  function renderDownloads() {
    const pending = new Map(), lists = Array.isArray(data.playlists) ? data.playlists : [];
    progressRows.clear(); lastProgress = '';
    id('om-download-new-playlist').disabled = !saved().length;
    id('om-download-playlists').replaceChildren(...(lists.length ? lists.map(playlistCard)
      : [empty('No playlists yet', 'Save songs in Collection, then make a playlist.')]));
    id('om-download-test').hidden = !data.downloadTest;
    id('om-copy-test').disabled = !data.reportReady;
    const waiting = data.tracks.filter(track => !['saved','failed'].includes(track.state));
    for (const track of waiting) batchOf(pending, track.batch).push(track);
    id('om-pause').hidden = !waiting.length && !data.paused;
    id('om-pause').textContent = data.paused ? 'Resume queue' : waiting.some(row => row.state === 'working') ? 'Pause after active' : 'Pause queue';
    id('om-pending').replaceChildren(...(pending.size ? [...pending.values()].map(rows => {
      const block = node('div', 'om-batch');
      if (rows[0].label) {
        const head = node('header'); head.append(node('strong', '', rows[0].label), node('small', '', count(rows.length))); block.append(head);
      }
      for (const track of rows) {
        const row = card(track, (jobStatus[track.state] || 'Queued') + retryLabel(track), track.state === 'working' ? [] : [
          button('✕', () => command('remove', track.key), 'om-round', `Remove ${track.title} from queue`)]);
        if (track.state === 'working') progressRing(track, row);
        block.append(row);
      }
      return block;
    }) : [empty('Queue is clear', 'Add songs from Find when you’re ready.') ]));
    const issues = data.tracks.filter(track => track.state === 'failed');
    id('om-failed').hidden = !issues.length;
    id('om-issues').replaceChildren(...issues.map(track => card(track,
      (failures[track.reason] || failures.helper) + (track.freshSearch ? ' · after fresh search' : ''), [
      ...(track.retryable ? [button('Retry', () => command('retry', track.key), 'om-link', `Retry ${track.title}`)] : []),
      button('✕', () => command('remove', track.key), 'om-round', `Dismiss ${track.title} download`),
    ])));
    const songs = saved();
    id('om-finished').replaceChildren(...(songs.length ? songs.slice(0, visibleLimit).map(track => card(track, 'Saved on this device', [node('span', 'om-round', '✓')]))
      : [empty('No finished downloads', 'Finished downloads appear here and in Collection.')]));
    if (songs.length > visibleLimit) id('om-finished').append(button('Show more', () => { visibleLimit += libraryPageSize; renderDownloads(); }, 'om-link om-more'));
  }

  function render() {
    const pending = data.tracks.filter(track => track.state !== 'saved').length;
    id('om-badge').hidden = !pending;
    id('om-badge').textContent = pending > 99 ? '99+' : pending;
    if (page === 'collection' && !id('offline-collection').hidden) renderCollection();
    if (page === 'downloads' && !id('offline-downloads').hidden) renderDownloads();
    if (page === 'find') syncFind();
  }
  let player = {}, dragging = false, seekUntil = 0;
  const time = value => `${Math.floor(value / 60000)}:${String(Math.floor(value / 1000) % 60).padStart(2, '0')}`;
  const text = (name, value) => { const field = id(name); if (field.textContent !== value) field.textContent = value; };
  function renderPlayer() {
    const track = byKey.get(player.key);
    id('om-mini').hidden = !track;
    id('om-chrome').hidden = !track && id('om-tabs').hidden;
    doc.classList.toggle('bbx-offline-playing', !!track);
    if (!track) {
      if (id('om-player').open) id('om-player').close();
      return;
    }
    text('om-mini-title', track.title); text('om-now-title', track.title); text('om-now-artist', track.artist);
    text('om-mini-state', player.problem ? 'Couldn’t play' : player.playing ? 'Playing offline'
      : player.ready ? 'Saved on this device' : 'Opening saved file…');
    id('om-play-error').hidden = !player.problem; text('om-play-error', player.problem || '');
    for (const name of ['om-player-art','om-mini-art']) setImage(id(name), artwork(track));
    const wantsPlayback = !!(player.playing || player.playWhenReady);
    for (const name of ['om-mini-toggle','om-play-toggle']) {
      text(name, wantsPlayback ? '❚❚' : '▶'); id(name).setAttribute('aria-label', wantsPlayback ? 'Pause' : 'Play');
      id(name).disabled = !player.ready && !player.problem;
    }
    id('om-previous').disabled = !player.previous; id('om-next').disabled = !player.next;
    const seek = id('om-seek'); seek.disabled = !player.ready; seek.max = Math.max(1, player.duration - 1);
    if (!dragging && Date.now() > seekUntil) seek.value = player.position;
    text('om-clock', player.ready ? `${time(dragging ? +seek.value : player.position)} / ${time(player.duration)}` : 'Opening saved file…');
  }
  function poll() {
    if (document.hidden) return;
    try {
      // Playback can outlive the WebView; recover the existing session on any re-opened screen.
      const next = bridge.player();
      const refresh = next !== lastPlayer || seekUntil && Date.now() > seekUntil;
      if (refresh) {
        player = JSON.parse(next); lastPlayer = next;
        if (Date.now() > seekUntil) seekUntil = 0;
      }
      if (views.has(state.view) || player.key) {
        const snapshot = bridge.library();
        if (snapshot !== last) updateLibrary(snapshot);
        if (page === 'downloads' && !id('offline-downloads').hidden) syncProgress();
      }
      if (refresh) renderPlayer();
    } catch { /* The shell may have been closed or expired. */ }
  }

  function syncView() {
    const music = views.has(state.view);
    if (music && state.view !== 'music') page = 'find';
    const find = state.view === 'music' && page === 'find';
    id('offline-collection').hidden = !music || page !== 'collection';
    id('offline-downloads').hidden = !music || page !== 'downloads';
    id('viewMusic').hidden = !find;
    id('om-tabs').hidden = !music;
    if (!find) instant.close();
    if (!music && id('om-playlist-dialog').open) id('om-playlist-dialog').close();
    doc.classList.toggle('bbx-offline-active', music);
    doc.classList.toggle('bbx-offline-find', find);
    if (music) {
      if (!musicAlbumCatalogV63 && !musicAlbumCatalogPromiseV63) loadMusicAlbumCatalogV63().then(render).catch(() => {});
      const musicLink = id('navMusic'), nav = musicLink.parentElement;
      for (const link of nav.querySelectorAll('.navlink')) link.classList.toggle('active', link === musicLink);
      const right = musicLink.getBoundingClientRect().right - nav.getBoundingClientRect().right;
      if (right > 0) nav.scrollLeft += right + 6;
    }
    for (const tab of id('om-tabs').querySelectorAll('button')) {
      if (tab.dataset.omPage === page) tab.setAttribute('aria-current','page'); else tab.removeAttribute('aria-current');
    }
    render(); renderPlayer(); poll();
  }
  const originalView = showView;
  showView = function (next) {
    if (next === 'music' && !views.has(state.view)) page = 'collection';
    const result = originalView.call(this, next);
    syncView(); return result;
  };
  function show(next) {
    page = next; visibleLimit = libraryPageSize;
    if (state.view !== 'music') showView('music'); else syncView();
    if (next === 'find' && id('musicSearchPane').hidden) loadMusicFeatured();
    window.scrollTo(0, 0);
  }
  const originalBack = window.bbxAndroidBack;
  window.bbxAndroidBack = () => {
    for (const dialog of [id('om-confirm'), id('om-player'), id('om-playlist-dialog')]) if (dialog.open) { dialog.close(); return true; }
    if (!id('settingsWrap').hidden) return originalBack?.() || false;
    if (!id('musicInstantV76').hidden) { instant.close(); return true; }
    if (state.view === 'musicGenre' || state.view === 'musicDetail') { show('find'); return true; }
    if (state.view === 'music') {
      if (page === 'find' && !id('musicSearchPane').hidden && id('musicTorrGrid').querySelector('.music-album-back-v63')) {
        id('musicTorrGrid').querySelector('.music-album-back-v63').click(); return true;
      }
      if (page !== 'collection') { show('collection'); return true; }
    }
    return originalBack?.() || false;
  };

  function confirmRemoval(message, description, remove) {
    const dialog = id('om-confirm');
    text('om-confirm-message', message); text('om-confirm-description', description);
    id('om-confirm-remove').onclick = () => { dialog.close(); remove(); };
    dialog.showModal();
  }
  id('om-confirm-cancel').onclick = () => id('om-confirm').close();
  function openPlaylistEditor(list = null) {
    editingPlaylistId = list?.id || '';
    id('om-playlist-title').textContent = list ? 'Edit playlist' : 'New playlist';
    id('om-playlist-save').textContent = list ? 'Save changes' : 'Create playlist';
    id('om-playlist-name').value = list?.name || '';
    const selected = new Set(Array.isArray(list?.keys) ? list.keys : []);
    id('om-playlist-tracks').replaceChildren(...saved().map(track => {
      const check = node('input'); check.type = 'checkbox'; check.value = track.key; check.checked = selected.has(track.key);
      const label = node('label'); label.append(check, document.createTextNode(`${track.title} · ${track.artist}`)); return label;
    }));
    id('om-playlist-dialog').showModal();
  }
  doc.classList.add('bbx-offline-shell');
  id('navMusic').addEventListener('click', () => { page = 'collection'; }, true);
  for (const tab of id('om-tabs').querySelectorAll('button')) tab.onclick = () => show(tab.dataset.omPage);
  id('om-add-songs').onclick = () => show('find'); id('om-saved-library').onclick = () => show('collection');
  id('om-copy-test').onclick = () => bridge.copyDownloadTestReport();
  id('om-pause').onclick = () => command(data.paused ? 'resume' : 'pause');
  id('om-now').onclick = () => id('om-player').showModal(); id('om-player-close').onclick = () => id('om-player').close();
  id('om-mini-toggle').onclick = id('om-play-toggle').onclick = () => play('toggle');
  id('om-previous').onclick = () => play('previous'); id('om-next').onclick = () => play('next');
  function stopPlayback() { play('stop'); id('om-player').close(); }
  id('om-stop').onclick = id('om-mini-stop').onclick = stopPlayback;
  id('closeSettings')?.setAttribute('aria-label', 'Close settings');
  id('om-seek').oninput = () => { dragging = true; renderPlayer(); };
  id('om-seek').onchange = event => { dragging = false; seekUntil = Date.now() + 600; play('seek', event.target.value); };
  id('om-seek').onpointercancel = () => { dragging = false; };
  id('om-download-new-playlist').onclick = () => openPlaylistEditor();
  id('om-playlist-close').onclick = () => { editingPlaylistId = ''; id('om-playlist-dialog').close(); };
  id('om-playlist-save').onclick = () => {
    const name = id('om-playlist-name').value.trim();
    const keys = [...id('om-playlist-tracks').querySelectorAll(':checked')].map(box => box.value);
    if (keys.length > 120) { toast('Choose up to 120 saved songs.'); return; }
    const action = editingPlaylistId ? 'playlist-update' : 'playlist-add';
    const payload = editingPlaylistId ? {id:editingPlaylistId,name,keys} : {name,keys};
    if (command(action, JSON.stringify(payload))) {
      editingPlaylistId = '';
      id('om-playlist-dialog').close();
    }
  };
  const resume = window.bbxAndroidResume;
  window.bbxAndroidResume = () => { resume?.(); poll(); };
  syncView();
  setInterval(poll, 400);
})();
