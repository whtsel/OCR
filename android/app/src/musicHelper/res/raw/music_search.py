"""Search YouTube Music through ytmusicapi's maintained, structured Songs parser."""
import json
import os
import re
import sys
from functools import partial
from urllib.parse import urlsplit

VIDEO_ID = re.compile(r'[A-Za-z0-9_-]{11}\Z')
MARKER = 'BBX_MUSIC_SEARCH:'
ART_HOSTS = {'i.ytimg.com', 'img.youtube.com', 'lh3.googleusercontent.com',
             'yt3.ggpht.com', 'yt3.googleusercontent.com'}


def _duration(value):
    try:
        seconds = int(float(value or 0))
    except (TypeError, ValueError, OverflowError):
        return 0
    return seconds if 0 < seconds <= 1800 else 0


def _artist_names(value):
    if not isinstance(value, list):
        return []
    names = []
    for artist in value:
        name = artist.get('name') if isinstance(artist, dict) else artist
        if isinstance(name, str):
            name = name.strip()[:120]
            if name and name not in names:
                names.append(name)
    return names[:8]


def _album_name(value):
    if isinstance(value, dict):
        value = value.get('name')
    return str(value or '').strip()[:240]


def _genre_name(row):
    value = row.get('genre')
    if not isinstance(value, str):
        return ''
    label = value.strip()[:80]
    return label if label and not any(ord(char) < 32 or ord(char) == 127 for char in label) else ''


def _artwork(thumbnails):
    if not isinstance(thumbnails, list):
        return ''
    safe = []
    for item in thumbnails:
        if not isinstance(item, dict) or not isinstance(item.get('url'), str):
            continue
        url = item['url']
        try:
            parsed = urlsplit(url)
            if (parsed.scheme != 'https' or parsed.hostname not in ART_HOSTS or parsed.port is not None
                    or parsed.username is not None or parsed.password is not None):
                continue
        except ValueError:
            continue
        try:
            width = int(item.get('width') or 0)
        except (TypeError, ValueError, OverflowError):
            width = 0
        safe.append((width, url))
    return max(safe, default=(0, ''))[1]


def normalize_song(row):
    """Map one ytmusicapi song into the existing Android provider-result contract."""
    if not isinstance(row, dict) or row.get('resultType') != 'song' or row.get('isAvailable') is False:
        return None
    video_id = str(row.get('videoId') or '')
    title = str(row.get('title') or '').strip()[:240]
    artists = _artist_names(row.get('artists'))
    artist = ' & '.join(artists)[:240]
    album = _album_name(row.get('album'))
    seconds = _duration(row.get('duration_seconds'))
    # Album and duration are optional on legitimate provider song rows. The video ID is the
    # playback source; missing display metadata must not make a search hit disappear.
    if not VIDEO_ID.fullmatch(video_id) or not title or not artist:
        return None
    artwork = _artwork(row.get('thumbnails')) or f'https://i.ytimg.com/vi/{video_id}/hqdefault.jpg'
    result = {
        'id':video_id, 'ytId':video_id, 'sourceId':video_id, 'provider':'youtube_music',
        'title':title, 'track':title, 'artist':artist, 'artists':artists,
        'album':album, 'albumId':str((row.get('album') or {}).get('id') or '')
            if isinstance(row.get('album'), dict) else '',
        'duration':seconds, 'artwork':artwork, 'thumbnail':artwork,
    }
    genre = _genre_name(row)
    if genre:
        result['genre'] = genre
    return result


def normalize_video(row):
    """Keep YouTube Music video matches as a source-backed fallback when Songs is empty."""
    if not isinstance(row, dict) or row.get('resultType') != 'video' or row.get('isAvailable') is False:
        return None
    if 'PODCAST' in str(row.get('videoType') or '').upper():
        return None
    video_id = str(row.get('videoId') or '')
    title = str(row.get('title') or '').strip()[:240]
    artists = _artist_names(row.get('artists'))
    if not artists:
        artist = str(row.get('artist') or row.get('channel') or '').strip()[:240]
        artists = [artist] if artist else []
    artist = ' & '.join(artists)[:240]
    if not VIDEO_ID.fullmatch(video_id) or not title or not artist:
        return None
    artwork = _artwork(row.get('thumbnails')) or f'https://i.ytimg.com/vi/{video_id}/hqdefault.jpg'
    result = {
        'id':video_id, 'ytId':video_id, 'sourceId':video_id, 'provider':'youtube_music',
        'sourceType':'video', 'title':title, 'track':title, 'artist':artist, 'artists':artists,
        'album':_album_name(row.get('album')),
        'albumId':str((row.get('album') or {}).get('id') or '')
            if isinstance(row.get('album'), dict) else '',
        'duration':_duration(row.get('duration_seconds')), 'artwork':artwork, 'thumbnail':artwork,
    }
    genre = _genre_name(row)
    if genre:
        result['genre'] = genre
    return result


def _ranked_rows(response, limit, allow_videos=False):
    rows, seen = [], set()
    for item in response if isinstance(response, list) else []:
        row = normalize_song(item)
        if row is None and allow_videos:
            row = normalize_video(item)
        if not row or row['sourceId'] in seen:
            continue
        seen.add(row['sourceId'])
        rows.append(row)
        if len(rows) >= limit:
            break
    return rows


def search_songs(client, query, limit=30):
    limit = max(1, min(40, int(limit)))
    # Prefer the dedicated Songs ranking. Some provider queries have only music-video results,
    # so retry YouTube Music's regular search when Songs has no usable source IDs.
    try:
        response = client.search(query, filter='songs', limit=limit, ignore_spelling=False)
    except Exception as filtered_error:
        try:
            response = client.search(query, limit=limit, ignore_spelling=False)
        except Exception:
            raise filtered_error
        return _ranked_rows(response, limit, allow_videos=True)
    rows = _ranked_rows(response, limit)
    if rows:
        return rows
    response = client.search(query, limit=limit, ignore_spelling=False)
    return _ranked_rows(response, limit, allow_videos=True)


def main():
    # The first argument is the existing yt-dlp zipapp path supplied by the Android launcher;
    # the next is the unpacked, byte-pinned pure-Python ytmusicapi runtime.
    _ytdlp_pin, package_path, query, *_options = sys.argv[1:]
    if not os.path.isdir(package_path):
        raise RuntimeError('The pinned YouTube Music search runtime is not installed.')
    sys.path.insert(0, package_path)

    import requests
    from ytmusicapi import YTMusic

    session = requests.Session()
    cert_file = os.environ.get('SSL_CERT_FILE')
    if cert_file:
        session.verify = cert_file
    # Bound each guest-context/search/continuation request; Java also cancels the whole process.
    session.request = partial(session.request, timeout=10)
    client = YTMusic(requests_session=session, language='en')
    if os.environ.get('BBX_MUSIC_SEARCH_WARMUP') == '1':
        return 0  # Import and initialize the pinned client at app startup, without a network request.
    rows = search_songs(client, query, 30)
    print(MARKER + json.dumps({'results':rows}, ensure_ascii=False, separators=(',', ':')), flush=True)
    return 0


if __name__ == '__main__':
    sys.exit(main())
