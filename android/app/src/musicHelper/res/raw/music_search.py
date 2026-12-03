"""Small provider search companion for the bundled v90 Music screen."""
import itertools
import json
import re
import sys
import urllib.parse

VIDEO_ID = re.compile(r'[A-Za-z0-9_-]{11}\Z')
DURATION = re.compile(r'^\d{1,3}:\d{2}(?::\d{2})?$')
YTM_SONGS_FILTER = 'EgWKAQIIAWoKEAoQAxAEEAkQBQ=='
MARKER = 'BBX_MUSIC_SEARCH:'


def search_url(query):
    return 'https://music.youtube.com/search?' + urllib.parse.urlencode(
        {'q': str(query or '')[:130], 'sp': YTM_SONGS_FILTER})


def duration_seconds(value):
    value = str(value or '').strip()
    if not DURATION.fullmatch(value):
        return 0
    parts = [int(part) for part in value.split(':')]
    if any(part >= 60 for part in parts[1:]):
        return 0
    if len(parts) == 2:
        return parts[0] * 60 + parts[1]
    return parts[0] * 3600 + parts[1] * 60 + parts[2]


def column_runs(column):
    if not isinstance(column, dict):
        return []
    renderer = (column.get('musicResponsiveListItemFlexColumnRenderer')
                or column.get('musicResponsiveListItemFixedColumnRenderer') or {})
    text = renderer.get('text') or {}
    runs = text.get('runs') if isinstance(text, dict) else None
    return runs if isinstance(runs, list) else []


def row_fields(renderer):
    """Read the title, linked credits, album, runtime, and cover from one Songs row."""
    if not isinstance(renderer, dict):
        return {}
    columns = renderer.get('flexColumns') if isinstance(renderer.get('flexColumns'), list) else []
    fixed = renderer.get('fixedColumns') if isinstance(renderer.get('fixedColumns'), list) else []
    title_runs = column_runs(columns[0]) if columns else []
    title = str(title_runs[0].get('text') or '').strip() if title_runs and isinstance(title_runs[0], dict) else ''
    artists, album, metadata = [], '', []
    seconds = 0
    for column in columns[1:] + fixed:
        for run in column_runs(column):
            if not isinstance(run, dict):
                continue
            label = str(run.get('text') or '').strip()
            if not label:
                continue
            parsed = duration_seconds(label)
            if parsed:
                seconds = seconds or parsed
            elif label not in ('•', '·', '|'):
                metadata.append(label)
            endpoint = run.get('navigationEndpoint') or {}
            browse = endpoint.get('browseEndpoint') or {}
            browse_id = str(browse.get('browseId') or '') if isinstance(browse, dict) else ''
            if browse_id.startswith('UC') and label not in artists:
                artists.append(label)
            elif browse_id.startswith(('MPRE', 'MPR')) and not album:
                album = label
    if not artists or not album:
        parts = []
        for label in metadata:
            for part in re.split(r'\s*[·•|]\s*', label):
                part = part.strip()
                if part and not duration_seconds(part) and part not in parts:
                    parts.append(part)
        if not artists and parts:
            artists = [parts[0]]
        if not album and len(parts) > 1:
            album = parts[1]
    artwork = ''
    try:
        thumbs = renderer['thumbnail']['musicThumbnailRenderer']['thumbnail']['thumbnails']
        thumbs = [item for item in thumbs if isinstance(item, dict) and isinstance(item.get('url'), str)]
        thumbs = [item for item in thumbs if urllib.parse.urlsplit(item['url']).hostname in ('i.ytimg.com', 'img.youtube.com')]
        if thumbs:
            artwork = max(thumbs, key=lambda item: int(item.get('width') or 0))['url']
    except (KeyError, TypeError, ValueError):
        pass
    return {'title':title[:240], 'artists':artists[:8], 'artist':' & '.join(artists)[:240],
            'album':album[:240], 'duration':seconds, 'artwork':artwork}


def patch_music_rows():
    """Preserve fields before yt-dlp flattens YouTube Music rows to watch URLs."""
    from yt_dlp.extractor.youtube._tab import YoutubeTabBaseInfoExtractor
    original = YoutubeTabBaseInfoExtractor._music_reponsive_list_entry
    if getattr(original, '_bbx_music_search', False):
        return

    def enriched(self, renderer):
        result = original(self, renderer)
        if not isinstance(result, dict):
            return result
        data = renderer.get('playlistItemData') or {}
        video_id = str(data.get('videoId') or '') if isinstance(data, dict) else ''
        if not VIDEO_ID.fullmatch(video_id):
            return result
        fields = row_fields(renderer)
        if fields.get('title'):
            result.update(fields)
            result.update({'id':video_id, 'ytId':video_id, 'sourceId':video_id,
                           'provider':'youtube_music', 'thumbnail':fields.get('artwork', '')})
        return result

    enriched._bbx_music_search = True
    YoutubeTabBaseInfoExtractor._music_reponsive_list_entry = enriched


def search_songs(engine, query, limit=12, patch=True):
    if patch:
        patch_music_rows()
    result = engine.extract_info(search_url(query), download=False, process=False)
    entries = result.get('entries') if isinstance(result, dict) else None
    rows = []
    for item in itertools.islice(entries or (), max(1, min(20, int(limit)))):
        if not isinstance(item, dict):
            continue
        video = item.get('sourceId') or item.get('ytId') or item.get('id')
        title = str(item.get('track') or item.get('title') or '').strip()[:240]
        artists = item.get('artists') if isinstance(item.get('artists'), list) else []
        artists = [str(value).strip()[:120] for value in artists if isinstance(value, str) and value.strip()][:8]
        artist = ' & '.join(artists) or str(item.get('artist') or '').strip()[:240]
        album = str(item.get('album') or '').strip()[:240]
        try:
            seconds = int(float(item.get('duration') or 0))
        except (ValueError, TypeError, OverflowError):
            seconds = 0
        seconds = seconds if 0 < seconds <= 1800 else 0
        artwork = str(item.get('artwork') or item.get('thumbnail') or '')
        if urllib.parse.urlsplit(artwork).hostname not in ('i.ytimg.com', 'img.youtube.com'):
            artwork = ''
        if not VIDEO_ID.fullmatch(str(video or '')) or not title or not artist or not album or not seconds:
            continue
        rows.append({'id':video, 'ytId':video, 'sourceId':video, 'provider':'youtube_music',
                     'title':title, 'track':title, 'artist':artist, 'artists':artists,
                     'album':album, 'duration':seconds, 'artwork':artwork, 'thumbnail':artwork})
    return rows


def main():
    pin, query, *options = sys.argv[1:]
    sys.path.insert(0, pin)
    from yt_dlp import YoutubeDL, parse_options
    params = parse_options(options).ydl_opts
    params['ignoreerrors'] = False
    with YoutubeDL(params) as engine:
        rows = search_songs(engine, query, 12)
    print(MARKER + json.dumps({'results':rows}, ensure_ascii=False, separators=(',', ':')), flush=True)
    return 0


if __name__ == '__main__':
    sys.exit(main())
