"""Synthetic YouTube Music Songs rows; no network, accounts, or audio."""
import importlib.util
from pathlib import Path
import sys
import unittest

android = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(android / 'vendor' / 'ytdlp'))
script = android / 'app/src/musicHelper/res/raw/music_search.py'
spec = importlib.util.spec_from_file_location('music_search', script)
search = importlib.util.module_from_spec(spec)
spec.loader.exec_module(search)


def column(runs, fixed=False):
    kind = 'musicResponsiveListItemFixedColumnRenderer' if fixed else 'musicResponsiveListItemFlexColumnRenderer'
    return {kind:{'text':{'runs':runs}}}


class TestMusicSearch(unittest.TestCase):
    def test_url_selects_songs_and_encodes_unicode_query(self):
        import urllib.parse
        url = search.search_url('North Signal — Quiet Signal')
        parsed = urllib.parse.urlsplit(url)
        query = urllib.parse.parse_qs(parsed.query)
        self.assertEqual(parsed.netloc, 'music.youtube.com')
        self.assertEqual(parsed.path, '/search')
        self.assertEqual(query['q'], ['North Signal — Quiet Signal'])
        self.assertEqual(query['sp'], [search.YTM_SONGS_FILTER])

    def test_song_row_retains_linked_credits_album_runtime_and_art(self):
        artist_id = 'UC' + 'a' * 22
        renderer = {
            'playlistItemData':{'videoId':'QUIETSIGN01'},
            'flexColumns':[
                column([{'text':'Quiet Signal'}]),
                column([
                    {'text':'North Signal', 'navigationEndpoint':{'browseEndpoint':{'browseId':artist_id}}},
                    {'text':' • '},
                    {'text':'Night Transit', 'navigationEndpoint':{'browseEndpoint':{'browseId':'MPREbRelease'}}},
                    {'text':' • '},
                    {'text':'3:05'},
                ]),
            ],
            'fixedColumns':[column([{'text':'3:05'}], fixed=True)],
            'thumbnail':{'musicThumbnailRenderer':{'thumbnail':{'thumbnails':[
                {'url':'https://i.ytimg.com/vi/QUIETSIGN01/mqdefault.jpg', 'width':320},
            ]}}},
        }
        fields = search.row_fields(renderer)
        self.assertEqual(fields['title'], 'Quiet Signal')
        self.assertEqual(fields['artist'], 'North Signal')
        self.assertEqual(fields['album'], 'Night Transit')
        self.assertEqual(fields['duration'], 185)
        self.assertEqual(fields['artwork'], 'https://i.ytimg.com/vi/QUIETSIGN01/mqdefault.jpg')

    def test_duration_parser_rejects_malformed_or_overflowing_minutes(self):
        self.assertEqual(search.duration_seconds('3:05'), 185)
        self.assertEqual(search.duration_seconds('1:02:03'), 3723)
        self.assertEqual(search.duration_seconds('3:70'), 0)
        self.assertEqual(search.duration_seconds('1:02:70'), 0)
        self.assertEqual(search.duration_seconds('live'), 0)

    def test_pinned_ytdlp_patch_preserves_structured_song_metadata(self):
        from yt_dlp import YoutubeDL
        from yt_dlp.extractor.youtube._tab import YoutubeTabBaseInfoExtractor

        renderer = {
            'playlistItemData':{'videoId':'QUIETSIGN01'},
            'flexColumns':[
                column([{'text':'Quiet Signal'}]),
                column([
                    {'text':'North Signal', 'navigationEndpoint':{'browseEndpoint':{'browseId':'UC' + 'a' * 22}}},
                    {'text':' • '},
                    {'text':'Night Transit', 'navigationEndpoint':{'browseEndpoint':{'browseId':'MPREbRelease'}}},
                    {'text':' • '},
                    {'text':'3:05'},
                ]),
            ],
        }
        search.patch_music_rows()
        with YoutubeDL({'quiet':True, 'no_warnings':True}) as engine:
            row = YoutubeTabBaseInfoExtractor(engine)._music_reponsive_list_entry(renderer)
        self.assertEqual(row['id'], 'QUIETSIGN01')
        self.assertEqual(row['sourceId'], 'QUIETSIGN01')
        self.assertEqual(row['provider'], 'youtube_music')
        self.assertEqual(row['title'], 'Quiet Signal')
        self.assertEqual(row['artist'], 'North Signal')
        self.assertEqual(row['album'], 'Night Transit')
        self.assertEqual(row['duration'], 185)

    def test_song_search_filters_incomplete_rows_and_preserves_provider_id(self):
        complete = {'id':'QUIETSIGN01', 'title':'Quiet Signal', 'artists':['North Signal'],
                    'album':'Night Transit', 'duration':185, 'artwork':'https://i.ytimg.com/cover.jpg'}
        incomplete = dict(complete, id='NOALBUM0001', album='')

        class Engine:
            def __init__(self): self.url = ''
            def extract_info(self, url, *, download, process):
                self.url = url
                self.assertions = (download, process)
                return {'entries':[complete, incomplete]}

        engine = Engine()
        rows = search.search_songs(engine, 'Quiet Signal', 12, patch=False)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['id'], 'QUIETSIGN01')
        self.assertEqual(rows[0]['sourceId'], 'QUIETSIGN01')
        self.assertEqual(rows[0]['provider'], 'youtube_music')
        self.assertEqual(engine.assertions, (False, False))
        self.assertIn('music.youtube.com/search?', engine.url)


if __name__ == '__main__':
    unittest.main()
