"""Structured YouTube Music Songs rows; no network, accounts, or audio."""
import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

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


class TestMusicSearch(unittest.TestCase):
    def test_ytmusicapi_songs_filter_uses_exact_query_and_more_candidates(self):
        client = FakeYTMusic([song()])
        rows = search.search_songs(client, 'North Signal — Quiet Signal', 30)
        self.assertEqual(client.calls, [('North Signal — Quiet Signal', {
            'filter':'songs', 'limit':30, 'ignore_spelling':True})])
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['id'], 'QUIETSIGN01')
        self.assertEqual(rows[0]['sourceId'], 'QUIETSIGN01')
        self.assertEqual(rows[0]['provider'], 'youtube_music')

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

    def test_search_returns_only_available_complete_song_rows_with_valid_provider_ids(self):
        rows = search.search_songs(FakeYTMusic([
            song(result_type='album'),
            song(video_id='bad-id'),
            song(available=False),
            song(artists=[]),
            song(album={'name':''}),
            song(duration=0),
            song(),
            song(),  # Duplicate provider IDs are returned only once.
        ]), 'Quiet Signal', 30)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['sourceId'], 'QUIETSIGN01')

    def test_search_limit_is_clamped_and_applied_to_results(self):
        client = FakeYTMusic([song(video_id=f'QUIET{n:06d}') for n in range(1, 7)])
        rows = search.search_songs(client, 'Quiet Signal', 2)
        self.assertEqual(client.calls[0][1]['limit'], 2)
        self.assertEqual(len(rows), 2)

    def test_artwork_is_restricted_to_trusted_https_hosts(self):
        row = song(artwork=[
            {'url':'http://i.ytimg.com/not-https.jpg', 'width':2000},
            {'url':'https://example.invalid/unknown.jpg', 'width':3000},
            {'url':'https://lh3.googleusercontent.com/ytm-cover', 'width':800},
        ])
        self.assertEqual(search.normalize_song(row)['artwork'], 'https://lh3.googleusercontent.com/ytm-cover')

    def test_bundled_runtime_imports_and_initializes_without_network(self):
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
                client._send_request = lambda endpoint, body, additionalParams='': response
                parsed = client.search('North Signal Quiet Signal', filter='songs', limit=1, ignore_spelling=True)
                self.assertEqual(parsed[0]['resultType'], 'song')
                normalized = search.normalize_song(parsed[0])
                self.assertEqual(normalized['sourceId'], 'QUIETSIGN01')
                self.assertEqual(normalized['artist'], 'North Signal')
                self.assertEqual(normalized['album'], 'Night Transit')
                self.assertEqual(normalized['duration'], 185)
            finally:
                sys.path.remove(folder)
                for name in list(sys.modules):
                    if name == 'ytmusicapi' or name.startswith(('ytmusicapi.', 'requests', 'urllib3', 'idna', 'certifi', 'charset_normalizer')):
                        sys.modules.pop(name, None)


if __name__ == '__main__':
    unittest.main()
