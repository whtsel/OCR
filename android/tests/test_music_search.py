"""Structured YouTube Music song and music-video source rows; no network, accounts, or audio."""
import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch

android = Path(__file__).resolve().parents[1]
script = android / 'app/src/musicHelper/res/raw/music_search.py'
spec = importlib.util.spec_from_file_location('music_search', script)
search = importlib.util.module_from_spec(spec)
spec.loader.exec_module(search)


def song(video_id='QUIETSIGN01', *, result_type='song', available=True, title='Quiet Signal',
         artists=None, album=None, duration=185, artwork=None):
    return {
        'resultType':result_type, 'isAvailable':available, 'videoId':video_id, 'title':title,
        'artists':artists if artists is not None else [{'name':'North Signal', 'id':'UC' + 'a' * 22}],
        'album':album if album is not None else {'name':'Night Transit', 'id':'MPREbRelease'},
        'duration_seconds':duration,
        'thumbnails':artwork if artwork is not None else [
            {'url':'https://i.ytimg.com/cover-small.jpg', 'width':120},
            {'url':'https://i.ytimg.com/cover-large.jpg', 'width':640},
        ],
    }


class FakeYTMusic:
    def __init__(self, rows):
        self.rows = rows
        self.calls = []

    def search(self, query, **kwargs):
        self.calls.append((query, kwargs))
        return self.rows


class MultiSearchYTMusic:
    def __init__(self, responses):
        self.responses = responses
        self.calls = []

    def search(self, query, **kwargs):
        self.calls.append((query, kwargs))
        return self.responses.get(kwargs.get('filter') or 'default', [])


class TestMusicSearch(unittest.TestCase):
    def test_ytmusicapi_songs_filter_uses_exact_query_and_more_candidates(self):
        client = FakeYTMusic([song()])
        rows = search.search_songs(client, 'North Signal — Quiet Signal', 30)
        self.assertEqual(client.calls, [('North Signal — Quiet Signal', {
            'filter':'songs', 'limit':30, 'ignore_spelling':False})])
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['id'], 'QUIETSIGN01')
        self.assertEqual(rows[0]['sourceId'], 'QUIETSIGN01')
        self.assertEqual(rows[0]['provider'], 'youtube_music')

    def test_empty_songs_search_uses_source_ranked_music_video_results(self):
        podcast = song(video_id='PODCASTID01', result_type='video')
        podcast['videoType'] = 'MUSIC_VIDEO_TYPE_PODCAST_EPISODE'
        client = MultiSearchYTMusic({
            'songs':[],
            'default':[
                song(result_type='artist'),
                song(video_id='VIDEOMATCH1', result_type='video', title='Firm Foundation'),
                podcast,
                song(video_id='invalid', result_type='video'),
            ],
        })
        rows = search.search_songs(client, 'Firm and strong', 30)
        self.assertEqual([call[1].get('filter') for call in client.calls], ['songs', None])
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['title'], 'Firm Foundation')
        self.assertEqual(rows[0]['artist'], 'North Signal')
        self.assertEqual(rows[0]['sourceId'], 'VIDEOMATCH1')
        self.assertEqual(rows[0]['provider'], 'youtube_music')
        self.assertEqual(rows[0]['sourceType'], 'video')

    def test_song_rows_map_artist_album_runtime_and_artwork(self):
        row = search.normalize_song(song(artists=[
            {'name':'North Signal', 'id':'UC' + 'a' * 22},
            {'name':'Guest Artist', 'id':'UC' + 'b' * 22},
        ]))
        self.assertEqual(row['title'], 'Quiet Signal')
        self.assertEqual(row['artist'], 'North Signal & Guest Artist')
        self.assertEqual(row['artists'], ['North Signal', 'Guest Artist'])
        self.assertEqual(row['album'], 'Night Transit')
        self.assertEqual(row['albumId'], 'MPREbRelease')
        self.assertEqual(row['duration'], 185)
        self.assertEqual(row['artwork'], 'https://i.ytimg.com/cover-large.jpg')

    def test_search_returns_available_song_rows_with_valid_provider_ids_and_credits(self):
        rows = search.search_songs(FakeYTMusic([
            song(result_type='album'),
            song(video_id='bad-id'),
            song(available=False),
            song(artists=[]),
            song(),
            song(),  # Duplicate provider IDs are returned only once.
        ]), 'Quiet Signal', 30)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['sourceId'], 'QUIETSIGN01')

    def test_search_keeps_valid_song_hits_when_album_or_duration_is_missing(self):
        rows = search.search_songs(FakeYTMusic([
            song(video_id='ALBUMMISS01', album={'name':''}),
            song(video_id='DURMISS0001', duration=0),
        ]), 'Quiet Signal', 30)
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[0]['album'], '')
        self.assertEqual(rows[0]['duration'], 185)
        self.assertEqual(rows[1]['album'], 'Night Transit')
        self.assertEqual(rows[1]['duration'], 0)
        self.assertTrue(all(search.VIDEO_ID.fullmatch(row['sourceId']) for row in rows))

    def test_search_limit_is_clamped_and_applied_to_results(self):
        client = FakeYTMusic([song(video_id=f'QUIET{n:06d}') for n in range(1, 7)])
        rows = search.search_songs(client, 'Quiet Signal', 2)
        self.assertEqual(client.calls[0][1]['limit'], 2)
        self.assertEqual(len(rows), 2)

    def test_artwork_is_restricted_to_trusted_https_hosts(self):
        row = song(artwork=[
            {'url':'http://i.ytimg.com/not-https.jpg', 'width':2000},
            {'url':'https://example.invalid/unknown.jpg', 'width':3000},
            {'url':'https://user@i.ytimg.com/private.jpg', 'width':1200},
            {'url':'https://i.ytimg.com:8443/not-default-port.jpg', 'width':1100},
            {'url':'https://lh3.googleusercontent.com/ytm-cover', 'width':800},
            {'url':'https://yt3.ggpht.com/artist-cover', 'width':640},
        ])
        self.assertEqual(search.normalize_song(row)['artwork'], 'https://lh3.googleusercontent.com/ytm-cover')

    def test_provider_id_supplies_artwork_when_search_row_has_no_thumbnail(self):
        row = search.normalize_song(song(video_id='NOARTWORK01', artwork=[]))
        self.assertEqual(row['artwork'], 'https://i.ytimg.com/vi/NOARTWORK01/hqdefault.jpg')
        self.assertEqual(row['thumbnail'], row['artwork'])
        self.assertNotIn('genre', row, 'YouTube Music search does not provide reliable per-recording genres')
        video = search.normalize_video(song(video_id='VIDNOART001', result_type='video', artwork=[]))
        self.assertEqual(video['thumbnail'], 'https://i.ytimg.com/vi/VIDNOART001/hqdefault.jpg')

    def test_only_explicit_track_genre_is_forwarded_not_a_result_category(self):
        source = song()
        source['genre'] = '  Dancehall & Reggae  '
        source['category'] = 'Pop Hits'
        self.assertEqual(search.normalize_song(source)['genre'], 'Dancehall & Reggae')
        source['genre'] = 'Pop\nHits'
        self.assertNotIn('genre', search.normalize_song(source))

    def test_bundled_runtime_imports_initializes_and_warms_without_network(self):
        archive = android / 'vendor/ytmusicapi-runtime.zip'
        with tempfile.TemporaryDirectory() as folder:
            with zipfile.ZipFile(archive) as bundle:
                bundle.extractall(folder)
            sys.path.insert(0, folder)
            try:
                import certifi
                import requests
                from ytmusicapi import YTMusic
                session = requests.Session()
                session.verify = certifi.where()
                client = YTMusic(requests_session=session, language='en')
                self.assertTrue(callable(client.search))
                self.assertTrue(session.verify.endswith('certifi/cacert.pem'))
                renderer = {
                    'playlistItemData':{'videoId':'QUIETSIGN01'},
                    'flexColumns':[
                        {'musicResponsiveListItemFlexColumnRenderer':{'text':{'runs':[{'text':'Quiet Signal'}]}}},
                        {'musicResponsiveListItemFlexColumnRenderer':{'text':{'runs':[
                            {'text':'North Signal','navigationEndpoint':{'browseEndpoint':{'browseId':'UC' + 'a' * 22}}},
                            {'text':' • '},
                            {'text':'Night Transit','navigationEndpoint':{'browseEndpoint':{'browseId':'MPREbRelease'}}},
                            {'text':' • '}, {'text':'3:05'},
                        ]}}},
                    ],
                    'overlay':{'musicItemThumbnailOverlayRenderer':{'content':{'musicPlayButtonRenderer':{
                        'playNavigationEndpoint':{'watchEndpoint':{'videoId':'QUIETSIGN01'}}}}}},
                    'thumbnail':{'musicThumbnailRenderer':{'thumbnail':{'thumbnails':[
                        {'url':'https://i.ytimg.com/cover.jpg','width':320},
                    ]}}},
                }
                response = {'contents':{'sectionListRenderer':{'contents':[
                    {'musicShelfRenderer':{'title':{'runs':[{'text':'Songs'}]},
                        'contents':[{'musicResponsiveListItemRenderer':renderer}]}}
                ]}}}
                calls = []
                def send(endpoint, body, additionalParams=''):
                    calls.append((endpoint, body))
                    return response
                client._send_request = send
                with patch.object(requests.Session, 'request', side_effect=AssertionError('startup warmup made a provider request')):
                    with patch.object(sys, 'argv', [str(script), 'yt-dlp', folder, '']):
                        with patch.dict(os.environ, {'BBX_MUSIC_SEARCH_WARMUP':'1'}):
                            self.assertEqual(search.main(), 0)

                normalized_rows = search.search_songs(client, 'North Signal Quiet Signal', 1)
                self.assertEqual(len(normalized_rows), 1)
                self.assertEqual(normalized_rows[0]['sourceId'], 'QUIETSIGN01')
                self.assertEqual(normalized_rows[0]['artist'], 'North Signal')
                self.assertEqual(normalized_rows[0]['album'], 'Night Transit')
                self.assertEqual(normalized_rows[0]['duration'], 185)
                from ytmusicapi.parsers.search import get_search_params
                self.assertEqual(calls[0][1]['params'], get_search_params('songs', None, False))
                self.assertNotEqual(calls[0][1]['params'], get_search_params('songs', None, True))
            finally:
                sys.path.remove(folder)
                for name in list(sys.modules):
                    if name == 'ytmusicapi' or name.startswith(('ytmusicapi.', 'requests', 'urllib3', 'idna', 'certifi', 'charset_normalizer')):
                        sys.modules.pop(name, None)


if __name__ == '__main__':
    unittest.main()
