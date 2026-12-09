"""Drive the full v90 APK and native Music player on a disposable x86 emulator.

Fixtures never request provider audio. The non-debuggable ARM64 build cannot use them.
--online-search checks broad YouTube Music queries and saved-only offline Find without downloading;
--live and --live-search are separate opt-in diagnostics that attempt real provider downloads.
"""
import argparse
import base64
from collections import Counter
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlsplit
from urllib.request import urlopen

from websocket import create_connection

import check_blackbox_p11 as p11

PKG = 'com.blackboxstream.mobile.offline.desktop'
SIDE_PKG = 'com.blackboxstream.mobile.offline.resolve'
DOWNLOAD_TEST_PKG = 'com.blackboxstream.mobile.offline.diagnostic4'
ACTIVITY = PKG + '/com.blackboxstream.mobile.V90Activity'
KWAKU, ESPRESSO = 'Kwaku the Traveller', 'Espresso'
TRACKS = {title: (video, seconds) for title, video, seconds in p11.SONGS}


@contextmanager
def page(package=PKG):
    p11.adb('shell', 'am', 'start', '-W', '-n', package + '/com.blackboxstream.mobile.V90Activity', timeout=35)
    pid = p11.adb('shell', 'pidof', '-s', package)
    port = int(p11.adb('forward', 'tcp:0', f'localabstract:webview_devtools_remote_{pid}'))
    try:
        until = time.monotonic() + 30
        tab = None
        while time.monotonic() < until:
            try:
                with urlopen(f'http://127.0.0.1:{port}/json', timeout=3) as response:
                    tab = next((t for t in json.load(response) if t.get('url') == 'https://blackbox.invalid/'), None)
                if tab:
                    break
            except (OSError, ValueError):
                pass
            time.sleep(.3)
        if tab is None:
            raise RuntimeError('No original v90 page in the emulator WebView')
        socket = create_connection(tab['webSocketDebuggerUrl'], suppress_origin=True, timeout=10)
        try:
            request = 0

            def js(expression):
                nonlocal request
                request += 1
                socket.send(json.dumps({'id': request, 'method': 'Runtime.evaluate', 'params': {
                    'expression': expression, 'returnByValue': True}}))
                while True:
                    reply = json.loads(socket.recv())
                    if reply.get('id') == request:
                        break
                if 'error' in reply or 'exceptionDetails' in reply.get('result', {}):
                    raise RuntimeError(f'{expression[:140]}: {reply}')
                return reply['result']['result'].get('value')

            yield js
        finally:
            socket.close()
    finally:
        p11.adb('forward', '--remove', f'tcp:{port}', check=False)


def wait(js, check, note, seconds=20, accept=bool):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        result = js(check)
        if accept(result):
            return result
        time.sleep(.28)
    state = js("(()=>{const l=JSON.parse(window.OfflineMusic?.library()||'{}'),grid=document.querySelector('#musicTorrGrid');"
               "return JSON.stringify({view:window.__BBX_STATE__?.view,connected:l.connected,"
               "collection:document.querySelector('#om-collection-count')?.textContent,lists:l.playlists?.map(p=>p.name),"
               "queue:l.tracks?.slice(0,4).map(t=>[t.title,t.state,t.reason]),player:window.OfflineMusic&&JSON.parse(OfflineMusic.player()),"
               "find:{query:document.querySelector('#musicQuery')?.value,message:document.querySelector('#musicMsg')?.textContent,"
               "meta:document.querySelector('#musicSearchMeta')?.textContent,"
               "instant:document.querySelector('#musicInstantV76')?.textContent.slice(0,260),"
               "results:[...(grid?.querySelectorAll('.music-result-v47')||[])].slice(0,5).map(c=>({"
               "title:c._omTrack?.title,artist:c._omTrack?.artist,hasSource:!!c._omTrack?.source,text:c.textContent.slice(0,120)}))}})})()")
    raise RuntimeError(f'{note}: {state}')


def click(js, selector):
    if not js(f"(()=>{{const b=document.querySelector({json.dumps(selector)}); if(!b||b.disabled)return false;b.click();return true}})()"):
        raise RuntimeError('Unavailable control ' + selector)


def play_collection_track(js, track):
    key = json.dumps(track.get('key', ''))
    album = json.dumps(track.get('album', ''))
    action = ("(()=>{const key=" + key + ",album=" + album + ";"
              "const rows=[...document.querySelectorAll('#om-releases [data-om-track-keys]')];"
              "const has=item=>{try{return JSON.parse(item.dataset.omTrackKeys||'[]').includes(key)}catch{return false}};"
              "let row=album?rows.find(item=>item.dataset.omReleaseAlbum===album&&has(item)):null;"
              "if(!row)row=rows.find(has);"
              "const button=row?.querySelector('[data-om-release-play]');"
              "if(!button||button.disabled)return false;button.click();return true})()")
    if not js(action):
        raise RuntimeError('No playable album or single for ' + str(track.get('title', 'saved track')))


def query(js, text, submit=True):
    js(f"document.getElementById('musicQuery').value={json.dumps(text)};"
       "document.getElementById('musicQuery').dispatchEvent(new Event('input',{bubbles:true}));")
    if submit:
        click(js, '#musicGo')


def airplane(enabled):
    p11.adb('shell', 'cmd', 'connectivity', 'airplane-mode', 'enable' if enabled else 'disable')
    p11.adb('shell', 'svc', 'wifi', 'disable' if enabled else 'enable')
    p11.adb('shell', 'svc', 'data', 'disable' if enabled else 'enable')
    if p11.adb('shell', 'settings', 'get', 'global', 'airplane_mode_on') != str(int(enabled)):
        raise RuntimeError('Android did not change airplane mode')


def force_stop():
    p11.adb('shell', 'am', 'force-stop', PKG)


@contextmanager
def recording_server(payloads, holds=None, unknown=(), before_headers=None, started=None, short_body=(), counts=None,
                     media_errors=None):
    """Real helper subprocesses over adb reverse; never contact a music provider."""
    holds = holds or {}
    before_headers = before_headers or {}
    media_errors = media_errors or {}
    get_counts = Counter() if counts is None else counts
    seen = set()
    count_lock = threading.Lock()

    class Fixture(BaseHTTPRequestHandler):
        def serve(self, send_body):
            data = payloads.get(self.path)
            if data is None:
                self.send_error(404)
                return
            if send_body:
                if started is not None:
                    started.add(self.path)  # HEAD probes do not count as opened source GETs.
                with count_lock:
                    get_counts[self.path] += 1
                    if self.path in media_errors and get_counts[self.path] > 1:
                        data = media_errors[self.path]  # Opening the source succeeded; the audio request failed.
            gate = before_headers.get(self.path) if send_body else None
            if gate is not None and not gate.wait(timeout=120):
                self.send_error(504)
                return
            if isinstance(data, int):
                self.send_error(data)
                return
            self.send_response(200)
            self.send_header('Content-Type', 'audio/mp4')
            if self.path not in unknown:
                self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            if send_body:
                try:
                    seen.add(self.path)
                    if self.path in short_body:
                        self.wfile.write(data[:len(data)//2])
                        return  # The announced Content-Length is larger; the helper must fail.
                    hold = holds.get(self.path)
                    if hold is None:
                        self.wfile.write(data)
                    else:
                        chunk = 128 * 1024
                        cut = 3 * chunk
                        for start in range(0, cut, chunk):
                            self.wfile.write(data[start:start + chunk])
                            self.wfile.flush()
                            time.sleep(.6)  # Let at least one real progress interval pass before holding.
                        if hold.wait(timeout=32):
                            self.wfile.write(data[cut:])
                except (BrokenPipeError, ConnectionResetError):
                    pass  # The generic extractor may close its initial metadata response.

        def do_GET(self):
            self.serve(True)

        def do_HEAD(self):
            self.serve(False)

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Fixture) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            p11.adb('reverse', 'tcp:19090', 'tcp:' + str(server.server_port))
            yield seen
        finally:
            for hold in set(holds.values()) | set(before_headers.values()):
                hold.set()
            p11.adb('reverse', '--remove', 'tcp:19090', check=False)
            server.shutdown()
            thread.join(timeout=5)


def entries(js):
    return js('JSON.parse(OfflineMusic.library()).tracks')


def write_fixture(target, data, package=PKG):
    p11.adb('shell', 'run-as', package, 'mkdir', '-p', str(Path(target).parent))
    # Use the shell protocol so ADB waits for the device write to close. A raw exec-in
    # stream can lose its trailing bytes or fail to reflect the device exit code.
    subprocess.run(['adb', 'shell', '-T', f"run-as {package} sh -c 'base64 -d > {target}'"],
                   input=base64.b64encode(data), check=True, timeout=14)
    verify_on_device(target, data, 'Staged ' + target, package)


def write_listing(track, entries, watch_errors=None, package=PKG):
    data = json.dumps(dict(entries=entries, watch_errors=watch_errors or {})).encode('utf-8')
    write_fixture(f'files/offline-music/fixture-listings/{track["key"]}.json', data, package)


def stage(track, data):
    write_fixture(f'files/offline-music/staging/{track["key"]}/audio.m4a', data)

def verify_on_device(path, data, label, package=PKG):
    # Hash the bytes in app storage, rather than reading a large binary buffer through ADB.
    output = p11.adb('shell', 'run-as', package, 'sha256sum', path)
    expected = hashlib.sha256(data).hexdigest()
    if not output.startswith(expected + ' '):
        raise RuntimeError(f'{label} bytes differ (expected {expected}, saw {output[:64]})')


def verify_bytes(track, data):
    verify_on_device(f'files/offline-music/saved/{track["key"]}.m4a', data, 'Saved ' + track['title'])


def open_music(js):
    wait(js, "!!document.querySelector('#engineDot.ok') && !!document.querySelector('.bbx-offline-shell')", 'Full v90 shell failed')
    click(js, '#navMusic')
    wait(js, "!document.querySelector('#offline-collection').hidden", 'Collection did not open from v90 Music')


def metered_connection(js):
    p11.adb('shell', 'cmd', 'connectivity', 'airplane-mode', 'disable')
    p11.adb('shell', 'svc', 'wifi', 'disable')
    p11.adb('shell', 'svc', 'data', 'enable')
    check = "(()=>{const q=JSON.parse(OfflineMusic.library());return q.connected&&q.metered})()"
    try:
        wait(js, check, 'No Android metered connection after enabling mobile data', 12)
        print('Metered test transport: emulator cellular')
    except RuntimeError:
        # Some runners lack an active virtual modem. Set the real Android metering policy
        # before enabling Wi-Fi, so a queued job cannot start on an unmetered connection.
        networks = p11.adb('shell', 'cmd', 'netpolicy', 'list', 'wifi-networks')
        for network in networks.splitlines():
            name, delimiter, _ = network.rpartition(';')
            if delimiter and name:
                p11.adb('shell', 'cmd', 'netpolicy', 'set', 'metered-network', name, 'true')
        p11.adb('shell', 'svc', 'wifi', 'enable')
        wait(js, check, 'Android did not report a metered Internet connection')
        print('Metered test transport: emulator Wi-Fi marked metered by Android')


def check_parallel(js, tone):
    for track in entries(js):
        if track['state'] != 'saved':
            js(f"OfflineMusic.queue('remove',{json.dumps(track['key'])})")
    click(js, '#om-tab-downloads')
    wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'The reconnect test did not begin offline')
    # Pause before adding fixtures: connectivity callbacks can otherwise start a helper
    # between the offline snapshot and pause, before its listing/server are ready.
    js("OfflineMusic.queue('pause','')")
    if not js("JSON.parse(OfflineMusic.library()).paused"):
        raise RuntimeError('The fixture queue did not pause before setup')
    tracks = [dict(ref=f'fixture:parallel:{k}', title=f'Parallel fixture {k}', artist='Fixture artist',
                   album='Synthetic AAC album', seconds=TRACKS[ESPRESSO][1], number=k, total=6) for k in range(1, 7)]
    request = json.dumps(dict(tracks=tracks[:5], label='Parallel fixture downloads'))
    js(f"OfflineMusic.queue('enqueue',{json.dumps(request)})")
    rows = [t for t in entries(js) if t['ref'].startswith('fixture:parallel:')]
    keys = [t['key'] for t in rows]
    if len(keys) != 5 or any(t['state'] != 'paused' for t in rows):
        raise RuntimeError('Five controlled jobs did not remain paused during fixture setup')
    if js("/Wi-Fi by default|Use mobile data/.test(document.querySelector('#offline-downloads').textContent)"):
        raise RuntimeError('Obsolete Wi-Fi/mobile download controls still in the UI')
    paths = [f'/PARALL{i:05d}.m4a' for i in range(1, 7)]
    for i, row in enumerate(rows, 1):
        video = f'PARALL{i:05d}'
        write_listing(row, [dict(id=video, title=row['title'], channel=row['artist'], duration=row['seconds'])])
    gate, last_gate, headers = threading.Event(), threading.Event(), threading.Event()
    holds = {path: gate if i < 5 else last_gate for i, path in enumerate(paths)}
    first_five = set(paths[:5])
    started = set()
    with recording_server(dict.fromkeys(paths, tone), holds, unknown=(paths[-1],),
                          before_headers=dict.fromkeys(first_five, headers), started=started) as seen:
        metered_connection(js)
        if not js("(()=>{const q=JSON.parse(OfflineMusic.library());return q.connected&&q.metered&&q.paused})()"):
            raise RuntimeError('The queue did not remain paused while the metered network came up')
        js("OfflineMusic.queue('resume','')")  # Release the deliberate setup pause after the link is ready.
        try:
            wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.progress()),keys={json.dumps(keys[:5])};"
                     "return Object.keys(p).length===5 && keys.every(k=>p[k]?.phase==='opening' && p[k].received===0)})()",
                 'Five selected sources did not start opening before any audio transfer', 55,
                 accept=lambda ready: ready and first_five.issubset(started))
        except RuntimeError as failure:
            progress = js('JSON.stringify(OfflineMusic.progress())')
            states = [(row['title'], row['state'], row.get('retry', 0), row.get('reason', ''))
                      for row in entries(js) if row['ref'].startswith('fixture:parallel:')]
            raise RuntimeError(f'{failure}; observed source GETs={sorted(started)}, '
                               f'transfers={sorted(seen)}, progress={progress}, queue={states}') from failure
        if started != first_five:
            progress = js('JSON.stringify(OfflineMusic.progress())')
            states = [(row['title'], row['state'], row.get('retry', 0), row.get('reason', ''))
                      for row in entries(js) if row['ref'].startswith('fixture:parallel:')]
            raise RuntimeError(f'Unexpected source GETs before the five-job barrier: '
                               f'expected={sorted(first_five)}, observed={sorted(started)}, '
                               f'progress={progress}, queue={states}')
        # Add the sixth only after five real source GETs are blocked at the barrier. This
        # prevents a legitimate retry from consuming a released slot and looking like a
        # concurrency-limit violation in a cumulative set of requested paths.
        sixth = json.dumps(dict(tracks=[tracks[5]], label='Parallel fixture downloads'))
        js(f"OfflineMusic.queue('enqueue',{json.dumps(sixth)})")
        rows = [t for t in entries(js) if t['ref'].startswith('fixture:parallel:')]
        keys = [t['key'] for t in rows]
        if len(keys) != 6:
            raise RuntimeError('The sixth controlled job was not queued')
        write_listing(rows[-1], [dict(id='PARALL00006', title=rows[-1]['title'],
                                     channel=rows[-1]['artist'], duration=rows[-1]['seconds'])])
        if rows[-1]['state'] != 'queued' or paths[-1] in started:
            progress = js('JSON.stringify(OfflineMusic.progress())')
            raise RuntimeError(f'The sixth job did not wait while five sources occupied the queue: '
                               f'sixth={rows[-1]["state"]}, sources={sorted(started)}, progress={progress}')
        headers.set()
        wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.progress()),keys={json.dumps(keys[:5])};"
                 f"return Object.keys(p).length===5 && keys.every(k=>p[k]?.phase==='downloading' && "
                 f"p[k].total==={len(tone)} && p[k].received>0 && p[k].received<p[k].total)}})()",
             'Five real transfers did not overlap with accurate totals on a metered connection', 32)
        wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.progress()),keys={json.dumps(keys[:5])};"
                 "const rings=[...document.querySelectorAll('#om-pending [role=progressbar][aria-valuenow]')];"
                 "return rings.length===5 && rings.every((e,i)=>{const j=p[keys[i]],n=+e.getAttribute('aria-valuenow');"
                 "return j && n>0 && n<100 && n===Math.floor(j.received/j.total*100)})})()",
             'Downloads did not show five rings with the actual transfer percentages', 8)
        if not all(path in seen for path in paths[:5]) or paths[-1] in seen:
            raise RuntimeError('Concurrent downloads exceeded the five-job window')
        click(js, '#om-pause')
        click(js, '[data-nav=movies]')
        gate.set()
        wait(js, f"(()=>{{const a=JSON.parse(OfflineMusic.library()).tracks.filter(t=>t.ref.startsWith('fixture:parallel:'));"
                 "return a.filter(t=>t.state==='saved').length===5 && a[5].state==='paused'})()",
             'Active Music downloads did not finish independently of the current page')
        click(js, '#navMusic')
        click(js, '#om-tab-downloads')
        click(js, '#om-pause')
        wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.progress())[{json.dumps(keys[-1])}];"
                 "const r=document.querySelector('#om-pending [role=progressbar]');"
                 "return p?.received>0 && p.total===0 && p.phase==='downloading' && "
                 "r?.classList.contains('is-indeterminate') && !r.hasAttribute('aria-valuenow') && "
                 "r.getAttribute('aria-valuetext').includes('Downloading')"
                 "})()", 'Unknown-length transfer did not show an indeterminate circle', 22)
        last_gate.set()
        wait(js, "JSON.parse(OfflineMusic.library()).tracks.every(t=>t.state==='saved')", 'The sixth job did not finish')
        if paths[-1] not in seen:
            raise RuntimeError('The last job bypassed the fixture transfer')
        for row in rows:
            verify_bytes(row, tone)
    print('::notice::PASS five source openings before any transfer, five overlapping transfers, and a sixth waiting for a slot and Resume')


def check_find(js, tone, package=PKG):
    if not js("document.querySelector('#viewMusic .music-hero-meta-v47').textContent.includes('Offline · saved downloads only')"):
        raise RuntimeError('Offline Find did not clearly show its saved-download-only mode')
    js("(()=>{window.__offlineSearchCalls=[];const request=window.bbxAndroidRequest;"
       "window.bbxAndroidRequest=(...args)=>{window.__offlineSearchCalls.push(String(args[0]));return request(...args)};return true})()")
    query(js, 'Joro Wizkid')
    wait(js, "(document.querySelector('#musicMsg')?.textContent||'').includes('No downloaded songs match')"
             " && !document.querySelector('#musicTorrGrid .music-result-v47')",
         'Offline Find exposed a bundled-catalogue song that is not downloaded')

    tracks = [
        dict(ref='fixture:offline-search:saved', title='Offline Find Fixture', artist='Fixture Artist',
             album='Offline Search Test', seconds=TRACKS[ESPRESSO][1]),
        dict(ref='fixture:offline-search:queued', title='Queued Only Fixture', artist='Queued Artist',
             album='Offline Search Test', seconds=TRACKS[ESPRESSO][1]),
    ]
    request = json.dumps(dict(tracks=tracks, label='Offline search fixture'))
    js(f"OfflineMusic.queue('enqueue',{json.dumps(request)})")
    fixture_rows = entries(js)
    saved = next(row for row in fixture_rows if row['ref'] == tracks[0]['ref'])
    queued = next(row for row in fixture_rows if row['ref'] == tracks[1]['ref'])
    write_fixture(f'files/offline-music/saved/{saved["key"]}.m4a', tone, package)
    js("OfflineMusic.queue('pause','')")  # Refresh the library snapshot after staging a test-only saved file.
    wait(js, f"JSON.parse(OfflineMusic.library()).tracks.find(t=>t.key==={json.dumps(saved['key'])})?.state==='saved'",
         'The offline search fixture did not appear in the saved library')
    click(js, '#om-tab-collection')
    wait(js, "document.querySelector('#om-releases').textContent.includes('Offline Search Test')",
         'The offline Find fixture album did not reach the Collection view')
    click(js, '#om-tab-find')

    query(js, 'Offline Find Fixture')
    wait(js, f"(()=>{{const rows=[...document.querySelectorAll('#musicTorrGrid .music-result-v47')];"
             f"return rows.length===1 && rows[0]._omTrack?.title==='Offline Find Fixture'"
             f" && rows[0]._omTrack?.savedKey==={json.dumps(saved['key'])}"
             " && !rows[0].querySelector('[data-music-play-control]').hidden})()",
         'Offline Find did not return the saved recording as a playable result')
    click(js, '#musicTorrGrid .music-result-v47 [data-music-play-control]')
    wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.player());return p.key==={json.dumps(saved['key'])} && p.playing && p.position>500}})()",
         'A saved offline search result did not play')
    js("OfflineMusic.playback('stop','')")
    wait(js, '!JSON.parse(OfflineMusic.player()).key', 'Stop did not clear saved-search playback')

    query(js, 'Queued Only Fixture')
    wait(js, "(document.querySelector('#musicMsg')?.textContent||'').includes('No downloaded songs match')"
             " && !document.querySelector('#musicTorrGrid .music-result-v47')",
         'Offline Find exposed a queued but not yet downloaded recording')
    query(js, 'Joro Wizkid')
    wait(js, "(document.querySelector('#musicMsg')?.textContent||'').includes('No downloaded songs match')"
             " && !document.querySelector('#musicTorrGrid .music-result-v47')",
         'Offline Find fell back to the bundled catalogue instead of Downloads')
    if js("window.__offlineSearchCalls.some(path=>path.startsWith('/api/mobile/music-search'))"):
        raise RuntimeError('Offline Find made an online YouTube Music request')

    js(f"OfflineMusic.queue('delete',{json.dumps(saved['key'])})")
    js(f"OfflineMusic.queue('remove',{json.dumps(queued['key'])})")
    wait(js, "JSON.parse(OfflineMusic.library()).tracks.length===0", 'Offline search fixtures were not cleaned up')
    click(js, '#musicClear')
    print('::notice::PASS offline Find searches and plays saved downloads only; queued/catalogue matches stay hidden and no online request is made')


def check_cold_seek(js, track, seconds):
    title, key = track['title'], track['key']
    play_collection_track(js, track)
    wait(js, "!document.querySelector('#om-mini').hidden", 'No mini-player')
    click(js, '#om-now')
    duration = int(wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.player());return p.key==='{key}'"
                            "&&p.playing&&p.position>700&&p.duration})()", 'Offline clock did not advance'))
    if abs(duration - 1000*seconds) > 1000:
        raise RuntimeError('Wrong duration for ' + title)
    wait(js, f"document.querySelector('#om-player').open && document.querySelector('#om-now-title').textContent==={json.dumps(title)}"
             " && !document.querySelector('#om-seek').disabled", 'Now Playing did not show the ready recording')
    js("(()=>{const el=document.getElementById('om-seek');el.value=Number(el.max)*.72;"
       "el.dispatchEvent(new Event('input'));el.dispatchEvent(new Event('change'))})()")
    jump = wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.player());return p.position>{duration//2}&&p.position}})()",
                'Offline seek did not reach the far side of the file')
    wait(js, f"JSON.parse(OfflineMusic.player()).position>{jump+800}", 'Clock did not advance after seek')
    click(js, '#om-player-close')
    print(f'::notice::PASS {title} synthetic fixture played and sought after a force-stop in airplane mode ({duration} ms, seek {jump} ms)')


def wait_android(probe, accept, failure, seconds=20):
    deadline = time.monotonic() + seconds
    last = ''
    while time.monotonic() < deadline:
        last = probe()
        if accept(last):
            return last
        time.sleep(.3)
    raise RuntimeError(f'{failure}: {last[-650:]}')


def music_session():
    dump = p11.adb('shell', 'dumpsys', 'media_session')
    for match in re.finditer(r'^( *)BlackBoxOfflineMusic ' + re.escape(PKG) + r'/[^\n]*\n', dump, re.M):
        details = re.match(r'(?:' + match[1] + r'  [^\n]*(?:\n|$))+', dump[match.end():])
        if details:
            return details[0]
    return ''


def check_background():
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Background playback check requires an offline device')
        data = json.loads(js('OfflineMusic.library()'))
        keys, = [p['keys'] for p in data['playlists'] if p['name'] == 'Offline fixture']
        by_key = {t['key']: t for t in data['tracks']}
        first, second = (by_key[key] for key in keys)
        click(js, '[aria-label="Play Offline fixture"]')
        duration = wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.player());return p.key==='{first['key']}'&&p.playing&&p.duration}})()",
                        'Saved playlist did not start')
        tail = duration - 9000
        js(f"OfflineMusic.playback('seek','{tail}')")
        wait(js, f"JSON.parse(OfflineMusic.player()).position>={tail - 300}", 'Background playlist seek did not land')

    # Leave BlackBox for a different app. From here, use system media state rather than
    # WebView timers, which intentionally stop while the activity is hidden.
    p11.adb('shell', 'am', 'start', '-W', '-a', 'android.settings.SETTINGS', timeout=35)
    settings_on_top = lambda dump: bool(re.search(r'(?:topResumedActivity|mResumedActivity).*com.android.settings/', dump))
    activity_dump = lambda: p11.adb('shell', 'dumpsys', 'activity', 'activities')
    wait_android(activity_dump, settings_on_top, 'Android Settings did not take the foreground')
    service_dump = lambda: p11.adb('shell', 'dumpsys', 'activity', 'services', PKG)
    wait_android(service_dump, lambda d: 'OfflineMusicService' in d and 'isForeground=true' in d,
                 'Saved audio lost its media playback foreground service')

    def in_state(state):
        # Newer Android dumps label the state (e.g. PLAYING(3)) instead of printing only its number.
        pattern = re.compile(rf'\bPlaybackState \{{state=(?:[A-Z_]+\()?{state}\b')
        return lambda dump: ('active=true' in dump and pattern.search(dump)
                             and any(second['title'] in line for line in dump.splitlines() if line.strip().startswith('metadata:')))

    wait_android(music_session, in_state(3), 'Saved playlist did not reach its next track behind Settings')
    p11.adb('shell', 'cmd', 'media_session', 'dispatch', 'pause')
    wait_android(music_session, in_state(2), 'Android media Pause did not pause the background track')
    p11.adb('shell', 'cmd', 'media_session', 'dispatch', 'play')
    wait_android(music_session, in_state(3), 'Android media Play did not resume behind Settings')
    if not settings_on_top(activity_dump()):
        raise RuntimeError('Background transport controls unexpectedly opened the app')
    with page() as js:
        open_music(js)
        wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.player());return p.key==='{second['key']}' && p.playing && p.position>750}})()",
             'Returning from Settings did not attach to the playing track')
        click(js, '#om-now')
        click(js, '#om-stop')
        wait(js, '!JSON.parse(OfflineMusic.player()).key', 'In-app Stop did not clear background playback')
    wait_android(service_dump, lambda d: 'OfflineMusicService' not in d, 'Stop did not release the media service')
    print('::notice::PASS saved playlist advanced while Settings was open offline, media Pause/Play worked, and Stop released the service')


def check_catalogue_album(tone, tone_seconds):
    title, ref, seconds = 'The Victory Song', 'album:d735721521:1:1', 175
    airplane(True)
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Queue is not offline for album fixture setup')
        if any(t['ref'] == ref or t['state'] != 'saved' for t in entries(js)):
            raise RuntimeError('Catalogue album trial requires a fresh slot with no other pending job')
        click(js, '#om-tab-find')
        wait(js, "!!musicAlbumCatalogV63?.byId.get('d735721521')", 'The packaged IRON BOY album did not load offline')
        js("(()=>{const catalog=musicAlbumCatalogV63,album=catalog.byId.get('d735721521');"
           "document.querySelector('#musicSearchPane').hidden=false;renderMusicAlbumDetailV63(album,catalog)})()")
        control = '#musicTorrGrid [aria-label="Queue The Victory Song"]:not(:disabled)'
        wait(js, f'!!document.querySelector({json.dumps(control)})', 'The exact IRON BOY album track is not listed in its tracklist')
        click(js, control)
        row, = [t for t in entries(js) if t['ref'] == ref]
        if (row['title'], row['artist'], row['album'], row['seconds'], row['state']) != (
                title, 'Black Sherif', 'IRON BOY', seconds, 'offline'):
            raise RuntimeError('Find lost the exact album recording identity')
    key = row['key']
    for file in (f'files/offline-music/staging/{key}', f'files/offline-music/saved/{key}.m4a'):
        p11.adb('shell', 'run-as', PKG, 'test', '!', '-e', file)
    # A PC-style listing. Open and transfer that chosen ID; the complete tone
    # has neither the catalogue duration nor the selected listing's reported duration.
    selected, remix = 'AUDIO000004', 'REMIX000004'
    source = dict(id=selected, title=title, channel='Black Sherif - Topic', duration=201)
    alternate = dict(source, id=remix, title=title + ' (Remix)', duration=seconds)
    write_listing(row, [alternate, source])
    route = f'/{selected}.m4a'
    counts = Counter()
    with recording_server({route: tone, f'/{remix}.m4a': tone}, counts=counts), page() as js:
        airplane(False)
        wait(js, f"JSON.parse(OfflineMusic.library()).tracks.some(t=>t.key==='{key}'&&t.state==='saved')",
             'The completed helper output was not published without verification', 75)
        if counts != {route: 2}:  # One open request and one transfer, not a second source extraction.
            raise RuntimeError(f'The desktop selector did not open and transfer just the chosen source: {counts}')
        verify_bytes(row, tone)
    force_stop()
    airplane(True)
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Cold album playback was not offline')
        check_cold_seek(js, row, tone_seconds)
    print('PASS a PC-style source saved and played without a second metadata or duration check')


def check_source_memory(tone):
    record = dict(ref='fixture:source-memory', title='Quiet Signal', artist='Test artist',
                  album='First edition', seconds=185)
    other = dict(record, album='Second edition')
    video = 'HINT0000001'
    route = f'/{video}.m4a'
    hint_file = 'no_backup/youtubedl-android/fixture-recording-sources-v1.json'

    def queue(js, *tracks):
        body = json.dumps(dict(tracks=tracks, label='Source memory check'))
        js(f"OfflineMusic.queue('enqueue',{json.dumps(body)})")
        return [next(row for row in entries(js) if row['ref'] == t['ref'] and row['album'] == t['album']) for t in tracks]

    def await_row(js, track, predicate, message):
        key = json.dumps(track['key'])
        return wait(js, f'JSON.parse(OfflineMusic.library()).tracks.find(t=>t.key==={key})', message, 55,
                    accept=lambda row: row is not None and predicate(row))

    def offline(js):
        airplane(True)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Source-memory trial requires an offline queue')

    def delete(js, row):
        js(f"OfflineMusic.queue('delete',{json.dumps(row['key'])})")
        if any(t['key'] == row['key'] for t in entries(js)):
            raise RuntimeError('Deleted source-memory fixture is still queued')

    def hints():
        return dict(json.loads(p11.adb('shell', 'run-as', PKG, 'cat', hint_file)))

    airplane(True)
    with page() as js:
        open_music(js)
        offline(js)
        first, = queue(js, record)
        write_listing(first, [dict(id=video, title=record['title'], channel=record['artist'], duration=record['seconds'])])
        counts = Counter()
        with recording_server({route: tone}, counts=counts):
            airplane(False)
            await_row(js, first, lambda t: t['state'] == 'saved', 'A new song did not save from the search listing')
            if counts != {route: 2} or hints().get(first['key']) != video:
                raise RuntimeError('A completed search save was not remembered for the exact track')
            verify_bytes(first, tone)
            offline(js)
        delete(js, first)
    force_stop()
    with page() as js:
        open_music(js)
        offline(js)
        repeated, distinct = queue(js, record, other)
        if repeated['key'] != first['key'] or distinct['key'] == first['key']:
            raise RuntimeError('Memory altered the track key or conflated distinct editions')
        # With no search results, only the previously saved edition can find audio.
        write_listing(repeated, [])
        write_listing(distinct, [])
        counts.clear()
        with recording_server({route: tone}, counts=counts):
            airplane(False)
            await_row(js, repeated, lambda t: t['state'] == 'saved', 'Cold re-save did not use the successful source')
            await_row(js, distinct, lambda t: t['reason'] == 'no-source', 'A different edition reused the successful source')
            if counts != {route: 2} or distinct['key'] in hints():
                raise RuntimeError('An unsaved edition made a transfer or changed the source cache')
            offline(js)
        delete(js, repeated)
        unavailable, = queue(js, record)
        write_listing(unavailable, [], {video: 'Video unavailable'})
        counts.clear()
        with recording_server({route: tone}, counts=counts):
            airplane(False)
            await_row(js, unavailable, lambda t: t['reason'] == 'no-source' and t.get('freshSearch'),
                      'A remembered source did not get its one fresh search when unavailable')
            if counts or unavailable['key'] in hints():
                raise RuntimeError('An unavailable remembered source was transferred or retained')
    p11.adb('shell', 'run-as', PKG, 'test', '!', '-e', 'no_backup/youtubedl-android/recording-sources-v1.json')
    print('::notice::PASS successful source reused after restart only for the exact edition; unavailable hint expired and refreshed once')


def check_fresh_search(tone):
    removed = 'Video unavailable. This video has been removed by the uploader.'
    unavailable = 'Video unavailable'
    cases = [
        ('Night Drive', 'Fixture Artist', 'Night Transit', 'STALE000001', 'FRESH000001', unavailable, None, 'saved'),
        ('Low Orbit', 'North Signal', 'Night Transit', 'STALE000002', 'FRESH000002', removed, removed, 'source-gone'),
        ('Daylight', 'Fixture Artist', 'Test Album', 'STALE000003', 'FRESH000003', unavailable, unavailable, 'source-unavailable'),
        ('Moonrise', 'Fixture Artist', 'Test Album', 'STALE000004', 'FRESH000004',
         unavailable + '. This video is private.', None, 'refused'),
    ]
    tracks = [dict(ref=f'fixture:refresh:{i}', title=title, artist=artist, album=album, seconds=185)
              for i, (title, artist, album, *_) in enumerate(cases)]
    routes = {'/COVER000001.m4a': tone}
    for _, _, _, _, new, _, _, _ in cases:
        routes[f'/{new}.m4a'] = tone
    counts = Counter()
    airplane(True)
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Fresh search trial started online')
        request = json.dumps(dict(tracks=tracks, label='Controlled source refresh'))
        js(f"OfflineMusic.queue('enqueue',{json.dumps(request)})")
        rows = {row['ref']: row for row in entries(js)}
        for track, (title, artist, _, old, new, before, after, _) in zip(tracks, cases):
            row = rows[track['ref']]
            first = dict(id=old, title=title, channel=artist + ' - Topic', duration=185)
            cover = dict(first, id='COVER000001', title=f'{title} (Cover)')
            replacement = dict(first, id=new, title=f'{title} (Official Audio)')
            watch_errors = {old: before}
            if after:
                watch_errors[new] = after
            write_listing(row, [first, cover, replacement], watch_errors)
        with recording_server(routes, counts=counts):
            airplane(False)
            for track, (*_, outcome) in zip(tracks, cases):
                row = rows[track['ref']]
                key = row['key']
                desired = "t.state==='saved'" if outcome == 'saved' else f"t.state==='failed' && t.reason==='{outcome}'"
                wait(js, f"(()=>{{const t=JSON.parse(OfflineMusic.library()).tracks.find(t=>t.key==='{key}');"
                         f"return {desired} && !t.retry}})()", f'Unexpected fresh search result for {row["title"]}', 45)
                if outcome == 'saved':
                    verify_bytes(row, tone)
                else:
                    p11.adb('shell', 'run-as', PKG, 'test', '!', '-e', f'files/offline-music/saved/{key}.m4a')
                    result = next(t for t in entries(js) if t['key'] == key)
                    if result.get('freshSearch', False) != (outcome != 'refused'):
                        raise RuntimeError(f'Fresh search status did not distinguish {outcome} from an access refusal')
            if counts != {'/FRESH000001.m4a': 2}:
                raise RuntimeError(f'Unexpected opens/transfers during the fresh search: {counts}')
        click(js, '#om-tab-downloads')
        wait(js, "document.querySelector('#om-issues').textContent.includes('Source unavailable · after fresh search')",
             'Downloads did not show that the replacement source was also unavailable')
    print('::notice::PASS plain source-unavailable recovery, one fresh search only, and no substitution after an access refusal')


def check_provider_refusal():
    airplane(True)
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Refusal trial started too early')
        record = dict(ref='fixture:provider-refused', title='Synthetic refusal', artist='Test artist',
                      album='Test album', seconds=172)
        request = json.dumps(dict(tracks=[record], label=''))
        js(f"OfflineMusic.queue('enqueue',{json.dumps(request)})")
        row, = [t for t in entries(js) if t['ref'] == record['ref']]
        if row['state'] != 'offline':
            raise RuntimeError('Synthetic refusal row did not wait for the fixture server')
        key, video = row['key'], 'DECLINE0001'
        write_listing(row, [dict(id=video, title=row['title'], channel=row['artist'], duration=row['seconds'])])
        route = f'/{video}.m4a'
        counts = Counter()
        click(js, '#om-tab-downloads')
        with recording_server({route: 403}, counts=counts):
            airplane(False)
            wait(js, f"(()=>{{const t=JSON.parse(OfflineMusic.library()).tracks.find(t=>t.key==='{key}');"
                     "return t.state==='failed' && t.reason==='refused' && !t.retryable})()",
                 'A provider refusal was treated as a retryable lookup or transfer error', 35)
            if counts != {route: 1}:
                raise RuntimeError(f'Provider refusal did not stop after one request: {counts}')
        wait(js, "document.querySelector('#om-issues').textContent.includes('Provider refused this recording')"
                 " && !document.querySelector('[aria-label=\"Retry Synthetic refusal\"]')",
             'Downloads did not show a non-retryable refusal')
        p11.adb('shell', 'run-as', PKG, 'test', '!', '-e', f'files/offline-music/saved/{key}.m4a')
        print('PASS explicit HTTP refusal stayed unsaved and appeared separately from interruptions')


def check_update(apk, tone, seconds):
    """Use two debug builds with the same signer to check the existing 1.5.4 Collection."""
    records = [dict(ref=f'fixture:update:{i}', title=title, artist='Test artist', album='Update test',
                    seconds=duration) for i, (title, duration) in enumerate(
                        [('Saved before update', seconds), ('Flagged before update', seconds + 26)])]
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Update fixture requires offline setup')
        if entries(js) or js('JSON.parse(OfflineMusic.library()).playlists.length'):
            raise RuntimeError('The update check requires a fresh 1.5.4 debug installation')
        request = json.dumps(dict(tracks=records, label=''))
        js(f"OfflineMusic.queue('enqueue',{json.dumps(request)})")
        saved, flagged = entries(js)
        route = f'/{flagged["key"]}.m4a'
        routes = {f'/{saved["key"]}.m4a': tone, route: tone}
        with recording_server(routes) as requests:
            airplane(False)
            wait(js, "JSON.parse(OfflineMusic.library()).tracks.map(t=>t.state).join(',')==='saved,failed'",
                 '1.5.4 did not flag the duration-mismatched fixture', 90)
            if requests != set(routes) or entries(js)[1]['reason'] != 'incomplete':
                raise RuntimeError('The control did not reach the extra file check')
            verify_bytes(saved, tone)
            airplane(True)
            wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Update trial is not offline')
        playlist = json.dumps(dict(name='Before update', keys=[saved['key']]))
        before = json.loads(js(f"OfflineMusic.queue('playlist-add',{json.dumps(playlist)})"))
        list_id = before['playlists'][0]['id']

    force_stop()
    p11.adb('install', '-r', apk, timeout=100)
    with page() as js:
        open_music(js)
        after = json.loads(js('OfflineMusic.library()'))
        if after['connected'] or (after['tracks'], after['playlists']) != (before['tracks'], before['playlists']):
            raise RuntimeError('An in-place update changed the saved, flagged, or playlist records')
        verify_bytes(saved, tone)
        check_cold_seek(js, saved, seconds)
        click(js, '#om-now')
        click(js, '#om-stop')
        click(js, '#om-tab-downloads')
        retry = '#om-issues [aria-label="Retry Flagged before update"]'
        wait(js, f'!!document.querySelector({json.dumps(retry)})', 'Old verification flag lost its Retry control')
        with recording_server({route: tone}) as requests:
            click(js, retry)
            if entries(js)[1]['state'] != 'offline':
                raise RuntimeError('Retry did not wait for the connection')
            airplane(False)
            wait(js, "JSON.parse(OfflineMusic.library()).tracks.every(t=>t.state==='saved')",
                 'The same completed audio was flagged again after an update', 65)
            if requests != {route}:
                raise RuntimeError('Retry did not fetch exactly the flagged recording')
            verify_bytes(flagged, tone)
            airplane(True)
            wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Fixture cleanup is not offline')
        js(f"OfflineMusic.queue('playlist-remove',{json.dumps(list_id)})")
        for row in (saved, flagged):
            js(f"OfflineMusic.queue('delete',{json.dumps(row['key'])})")
        if entries(js) or js('JSON.parse(OfflineMusic.library()).playlists.length'):
            raise RuntimeError('Update fixtures were not removed before the rest of the smoke test')
    print('::notice::PASS same-signer 1.5.4 update kept saved bytes, playlist and Retry; the same audio previously flagged now saved')


def check_download_test(apk, tone):
    pkg = DOWNLOAD_TEST_PKG
    airplane(True)
    p11.adb('install', apk, timeout=100)
    p11.adb('shell', 'run-as', pkg, 'mkdir', '-p', 'files/offline-music')
    p11.adb('shell', 'run-as', pkg, 'touch', 'files/offline-music/fixture-only')
    cases = [
        (ESPRESSO, 'Sabrina Carpenter', "Short n' Sweet", 175, 'TESTCTRL001', 'saved', 'publish file'),
        ('Source rejection', 'Test artist', 'Synthetic', 185, 'TESTOPEN001', 'refused', 'open source'),
        ('Media rejection', 'Test artist', 'Synthetic', 185, 'TESTBODY001', 'refused', 'audio transfer'),
        ('Unknown detail', 'Test artist', 'Synthetic', 185, 'TESTPRIV001', 'refused', 'open source'),
        ('Recovered source', 'Test artist', 'Synthetic', 185, 'TESTOLD0001', 'saved', 'publish file'),
    ]
    records = [dict(ref=f'fixture:download-test:{i}', title=title, artist=artist, album=album, seconds=seconds)
               for i, (title, artist, album, seconds, *_) in enumerate(cases)]
    with page(pkg) as js:
        open_music(js)
        click(js, '#om-tab-downloads')
        wait(js, "!document.querySelector('#om-download-test').hidden && document.querySelector('#om-copy-test').disabled"
                 " && !JSON.parse(OfflineMusic.library()).connected", 'Download Test did not start empty and offline')
        if entries(js) or js('OfflineMusic.downloadTestReport()'):
            raise RuntimeError('Download Test shared the original app’s data')
        request = json.dumps(dict(tracks=records, label='Controlled report test'))
        js(f"OfflineMusic.queue('enqueue',{json.dumps(request)})")
        rows = {row['title']: row for row in entries(js)}
        for title, artist, _, seconds, video, _, _ in cases:
            item = dict(id=video, title=title, channel=artist + ' - Topic', duration=seconds)
            listing, watch_errors = [item], {}
            if video == 'TESTPRIV001':
                watch_errors[video] = 'Video unavailable. Test detail https://example.invalid/?token=TEST_ONLY_SECRET'
            elif video == 'TESTOLD0001':
                watch_errors[video] = 'Video unavailable'
                listing.append(dict(item, id='TESTNEW0001', title=title + ' (Official Audio)'))
            write_listing(rows[title], listing, watch_errors, package=pkg)
        esp, denied = '/TESTCTRL001.m4a', '/TESTOPEN001.m4a'
        media, recovered = '/TESTBODY001.m4a', '/TESTNEW0001.m4a'
        counts = Counter()
        with recording_server({esp: tone, denied: 403, media: tone, recovered: tone},
                              counts=counts, media_errors={media: 403}):
            airplane(False)
            expected = {title: result for title, _, _, _, _, result, _ in cases}
            wait(js, f"JSON.parse(OfflineMusic.library()).tracks.every(t => {{const outcome = {json.dumps(expected)}[t.title];"
                     "return outcome === 'saved' ? t.state === 'saved' : t.state === 'failed' && t.reason === outcome})",
                 'The diagnostic build did not reproduce the controlled saves and failures', 80)
            if counts != {esp: 2, denied: 1, media: 2, recovered: 2}:
                raise RuntimeError(f'Reporting changed the original provider requests: {counts}')
        report = js('OfflineMusic.downloadTestReport()')
        parts = report.split('\n\n')[1:]
        if len(parts) != 6 or 'Download Test 4' not in report or 'bundled helper 2026.10.26' not in report:
            raise RuntimeError('The detailed report did not include one row per real attempt and helper version')
        peak = 0
        for part in parts:
            jobs = re.search(r'Queue jobs \(start/transfer/peak\): (\d)/([1-5]|–)/([1-5])', part)
            points = re.search(r'(?m)^  Timeline: (.*)$', part)
            if not jobs or not points or not 1 <= int(jobs[1]) <= int(jobs[3]):
                raise RuntimeError(f'The report lost queue or phase timings: {part}')
            times = [int(point.rsplit('=', 1)[1]) for point in points[1].split('; ')]
            if times != sorted(times) or 'helper launched=' not in points[1] or 'helper ended=' not in points[1]:
                raise RuntimeError(f'The report did not keep monotonic helper timings: {part}')
            peak = max(peak, int(jobs[3]))
        if peak < 2 or not re.search(r'Link: (?:Wi-Fi|cellular|ethernet|VPN|other transport), (?:un)?metered, (?:not )?validated', report):
            raise RuntimeError('The report lost overlapping jobs or coarse Android network capabilities')
        for title, _, _, _, video, outcome, stage in cases:
            notes = [part for part in parts if part.startswith(title + ' — ')]
            source = 'TESTNEW0001' if video == 'TESTOLD0001' else video
            result = next((n for n in notes if f'Source: {source}' in n and f'Stage: {stage} | Result: {outcome}' in n), None)
            if result is None:
                raise RuntimeError(f'The test report lost the actual source, stage or result for {title}')
            if video == 'TESTOLD0001':
                if not any('Next: fresh search' in n and 'source-unavailable' in n for n in notes):
                    raise RuntimeError('The report lost the original unavailable attempt before the fresh search')
                if 'Excluded: TESTOLD0001' not in result or 'artist/title search=' not in result:
                    raise RuntimeError('The report lost the excluded source and timing of the fresh search')
            if video in ('TESTOPEN001', 'TESTBODY001') and f'Errors: HTTP 403 ({stage} +' not in result:
                raise RuntimeError(f'The report lost the real HTTP status and its phase for {title}')
            if stage in ('audio transfer', 'publish file'):
                if not re.search(r'(?m)^  Media: format .* \| (?:mp4|m4a) \| .* \| http\b', result) or 'audio transfer=' not in result:
                    raise RuntimeError(f'The report lost the selected transport or media format for {title}')
            elif 'Media:' in result or 'audio transfer=' in result:
                raise RuntimeError(f'The report incorrectly marked a transfer for {title}')
            if stage == 'publish file' and not all(mark in result for mark in ('first byte progress=', 'finish audio=', 'publish file=', f'Published: {len(tone)} B')):
                raise RuntimeError(f'The report lost successful transfer/publication evidence for {title}')
            if video == 'TESTBODY001' and ('first byte progress=' in result or 'Received: 0 B reported | Published: 0 B' not in result):
                raise RuntimeError('A media 403 before the first byte was reported as partial or saved')
        if re.search(r'://|127\.0\.0\.1|TEST_ONLY_SECRET', report):
            raise RuntimeError('The report copied a raw helper URL/token')
        wait(js, "!document.querySelector('#om-copy-test').disabled", 'The test report was not copyable')
        click(js, '#om-copy-test')
    p11.adb('shell', 'am', 'force-stop', pkg)
    airplane(True)
    with page(pkg) as js:
        open_music(js)
        if js('OfflineMusic.downloadTestReport()') != report:
            raise RuntimeError('The safe download report did not survive reopening the app')
    print('::notice::PASS Download Test distinguished a source-open 403 from a media-transfer 403, confirmed the fresh search and control, and retained only safe report data')


def smoke(apk, root, upgrade_from=None, side_by_side=None, download_test=None):
    tones = {}
    for i, (title, (video, seconds)) in enumerate(TRACKS.items()):
        target = root / f'{video}.m4a'
        p11.run('ffmpeg', '-nostdin', '-v', 'error', '-f', 'lavfi', '-i', f'sine=frequency={440 + 220*i}:duration={seconds}',
                '-c:a', 'aac', '-movflags', '+faststart', target, timeout=30)
        tones[title] = target.read_bytes()
    p11.adb('install', upgrade_from or apk, timeout=100)
    p11.adb('shell', 'wm', 'size', '720x1560')
    p11.adb('shell', 'wm', 'density', '320')
    p11.adb('shell', 'run-as', PKG, 'mkdir', '-p', 'files/offline-music')
    p11.adb('shell', 'run-as', PKG, 'touch', 'files/offline-music/fixture-only')
    airplane(True)
    if upgrade_from:
        check_update(apk, tones[ESPRESSO], TRACKS[ESPRESSO][1])
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Android did not enter offline mode')
        click(js, '[data-nav=movies]')
        wait(js, "!document.querySelector('#viewBrowse').hidden && document.querySelector('#browseGrid').textContent.includes('TMDB key') && document.querySelector('#om-tabs').hidden", 'Movies/TMDB navigation regressed')
        click(js, '[data-nav=library]')
        wait(js, "!document.querySelector('#viewLibrary').hidden && !!document.querySelector('.android-library-tools')", 'Original Library navigation regressed')
        if not js("!!document.querySelector('#navShare') && !!document.querySelector('#settingsWrap[data-platform=android]')"):
            raise RuntimeError('Local Share or native settings missing')
        click(js, '#navMusic')
        click(js, '#om-tab-find')
        wait(js, "!document.querySelector('#viewMusic').hidden && document.querySelector('#viewMusic h1').textContent==='Find your sound.' && document.querySelectorAll('#musicGenreChips button').length===14", 'Find does not show the original v90 Music')
        if not js("!document.querySelector('#music-shelf-trending-now').hidden"):
            raise RuntimeError('Missing v90 trending shelf')
        print('::notice::PASS full v90 launch, Movies, Library and Settings; Find uses the original Music hero, 14 genres and shelves')
        check_find(js, tones[ESPRESSO])

        wait(js, "!!musicAlbumCatalogV63?.byId.get('1752214909')", 'The included v90 album browser did not load')
        ordered = js("musicAlbumCatalogV63.byId.get('1752214909').rawTracks.map(track=>track[0])")
        if len(ordered) != 12 or ordered[6] != ESPRESSO:
            raise RuntimeError(f'Wrong v90 Short n’ Sweet tracklist: {ordered}')
        if not js("(()=>{const catalog=musicAlbumCatalogV63,album=catalog.byId.get('1752214909');"
                  "document.querySelector('#musicSearchPane').hidden=false;renderMusicAlbumDetailV63(album,catalog);return true})()"):
            raise RuntimeError('Could not open the included album from the offline browser')
        wait(js, "!!document.querySelector('.music-album-detail-v63 [data-album-download-v63]')", 'Album detail did not render')
        click(js, '.music-album-detail-v63 [data-album-download-v63]')
        album = entries(js)
        if [track['title'] for track in album] != ordered or len({t['batch'] for t in album}) != 1:
            raise RuntimeError(f'The complete ordered album was not queued in one batch: {album}')
        for track in album:
            js(f"OfflineMusic.queue('remove',{json.dumps(track['key'])})")
        click(js, '#musicClear')
        query(js, 'Short n Sweet', submit=False)
        wait(js, "(document.querySelector('#musicInstantV76')?.textContent||'').includes('No downloaded songs match')"
                 " && !document.querySelector('#musicInstantV76 [data-kind=album]')",
             'Offline instant search exposed a bundled album that is not downloaded')
        click(js, '#musicClear')
        click(js, '#musicGenreChips button:first-child')
        wait(js, "!document.querySelector('#viewMusicGenre').hidden && !!document.querySelector('[data-genre-queue]')", 'Original v90 genre page did not open')
        click(js, '[data-genre-queue]')
        genre = entries(js)
        if len(genre) != 30 or len({t['batch'] for t in genre}) != 1:
            raise RuntimeError('Genre Queue all did not produce one 30-track batch')
        for track in genre:
            js(f"OfflineMusic.queue('remove',{json.dumps(track['key'])})")
        # An in-place upgrade may preserve a user's paused-queue preference; this fixture
        # asserts offline connectivity, not that unrelated preference. Refresh the WebView's
        # cached queue state too: the pause button toggles from that UI snapshot.
        js("OfflineMusic.queue('resume','')")
        click(js, '#om-tab-downloads')
        retry_tracks = [
            dict(ref='fixture:retry:kwaku', title=KWAKU, artist='Black Sherif', album='Retry Fixture',
                 seconds=TRACKS[KWAKU][1], number=1, total=2),
            dict(ref='album:1752214909:1:7', title=ESPRESSO, artist='Sabrina Carpenter', album='Short n’ Sweet',
                 albumId='1752214909', seconds=TRACKS[ESPRESSO][1], disc=1, number=7, total=12),
        ]
        retry_request = json.dumps(dict(tracks=retry_tracks, label='Retry fixtures'))
        js(f"OfflineMusic.queue('enqueue',{json.dumps(retry_request)})")
        wait(js, "!document.querySelector('#om-pause').hidden && document.querySelector('#om-pause').textContent==='Pause queue'",
             'The Downloads controls did not refresh the new offline queue')
        pending = entries(js)
        if [track['title'] for track in pending] != [KWAKU, ESPRESSO] or any(t['state'] != 'offline' for t in pending):
            raise RuntimeError(f'Synthetic retry recordings did not queue offline: {pending}')
        click(js, '#om-pause')
        if not all(t['state'] == 'paused' for t in entries(js)):
            raise RuntimeError('Pause did not stop pending jobs')
        click(js, '#om-pause')
        if not all(t['state'] == 'offline' for t in entries(js)):
            raise RuntimeError('Resume ignored the network restriction')
        if not js("document.querySelector('#musicInstantV76').hidden"):
            raise RuntimeError('Search suggestions leaked into Downloads')
        print('::notice::PASS offline saved-only Find, v90 album browsing and queue batches, plus retry and pause fixtures')
    force_stop()
    # A complete-looking file in staging is not a completed helper run in this attempt.
    stage(pending[0], tones[KWAKU])
    # Formerly pinned catalogue rows now use the same listing search as any other song.
    selected = {KWAKU: 'SONGSRC0001', ESPRESSO: 'SONGSRC0002'}
    for row in pending:
        write_listing(row, [dict(id=selected[row['title']], title=row['title'], channel=row['artist'], duration=row['seconds'])])
    kwaku_route = f'/{selected[KWAKU]}.m4a'
    short = {kwaku_route}
    routes = {f'/{video}.m4a': tones[title] for title, video in selected.items()}
    counts = Counter()
    with recording_server(routes, short_body=short, counts=counts) as received, page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Android reconnected before queue recovery')
        if [t['state'] for t in entries(js)] != ['offline', 'offline']:
            raise RuntimeError('Queue did not survive force-stop')
        click(js, '#om-tab-downloads')
        airplane(False)
        # A busy emulator can miss the first two-second window. Check the visible
        # retry indicator; exact retry count is enforced by the GETs below.
        wait(js, "JSON.parse(OfflineMusic.library()).tracks[0].state==='retrying' && "
                 "/Retry [1-3] of 3/.test(document.querySelector('#om-pending').textContent)",
             'A short transfer did not show an automatic retry', 40)
        retry_steps = set()
        def exhausted(state):
            rows = state.get('tracks', []) if isinstance(state, dict) else []
            retry_steps.update(int(row.get('retry', 0)) for row in rows[:1])
            return [row.get('state') for row in rows] == ['failed', 'saved']
        wait(js, 'JSON.parse(OfflineMusic.library())',
             'An exhausted download was published or stopped the independent job', 115, accept=exhausted)
        failed, complete = entries(js)
        # A retry can fail before it issues a media GET (for example during source opening).
        # Observe all three retry states, and bound Kwaku's requests without assuming each
        # helper process necessarily reaches both the open and transfer endpoints.
        kwaku_gets = counts.get(kwaku_route, 0)
        expected_espresso_gets = 2
        if (not failed['retryable'] or received != set(routes) or max(retry_steps, default=0) != 3
                or kwaku_gets not in (6, 8) or counts.get(f'/{selected[ESPRESSO]}.m4a', 0) != expected_espresso_gets):
            raise RuntimeError(f'Expected three retries without publishing stale staging: '
                               f'retry states={sorted(retry_steps)}, requests={counts}')
        p11.adb('shell', 'run-as', PKG, 'test', '!', '-e', f'files/offline-music/saved/{failed["key"]}.m4a')
        verify_bytes(complete, tones[ESPRESSO])
        airplane(True)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Android did not drop its active network before retry')
        click(js, '#om-tab-downloads')
        retry = f'#om-issues [aria-label="Retry {KWAKU}"]'
        wait(js, f'!!document.querySelector({json.dumps(retry)})', 'The exact failed recording did not appear in Needs attention')
        click(js, retry)
        wait(js, "JSON.parse(OfflineMusic.library()).tracks[0].state==='offline'", 'Retry did not respect offline mode')
        counts.clear()
        airplane(False)
        wait(js, "(()=>{const t=JSON.parse(OfflineMusic.library()).tracks[0];"
                 "return t.state==='retrying' && t.retry===3})()",
             'Manual Retry did not start a fresh bounded series of attempts', 65)
        click(js, '#om-pause')
        wait(js, "JSON.parse(OfflineMusic.library()).tracks[0].state==='paused'", 'Pause ignored a pending retry')
        time.sleep(8.2)  # Let the third retry's eight-second backoff expire while paused.
        if counts != {kwaku_route: 6}:
            raise RuntimeError(f'An automatic retry did not wait for Resume: {counts}')
        short.clear()
        click(js, '#om-pause')
        wait(js, "JSON.parse(OfflineMusic.library()).tracks.every(t=>t.state==='saved')",
             'The third automatic retry did not save after Resume', 65)
        if counts != {kwaku_route: 8}:
            raise RuntimeError(f'The automatic retry did not transfer the full recording once: {counts}')
        verify_bytes(failed, tones[KWAKU])
        click(js, '#om-tab-downloads')
        click(js, '#om-download-new-playlist')
        js("document.getElementById('om-playlist-name').value='Offline fixture'; document.querySelectorAll('#om-playlist-tracks input').forEach(i=>i.checked=true)")
        click(js, '#om-playlist-save')
        if js("document.querySelector('#om-playlist-dialog').open") or not js("JSON.parse(OfflineMusic.library()).playlists.some(l=>l.name==='Offline fixture' && l.keys.length===2)"):
            raise RuntimeError('The playlist did not commit both exact saved songs')
        print('::notice::PASS three automatic retries, no partial save, independent queue progress, pause/resume, and complete bytes on recovery')
    force_stop()
    airplane(True)
    p11.adb('logcat', '-c')
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'The cold playback test phone is not offline')
        wait(js, "document.querySelector('#om-collection-count').textContent==='2 songs available offline' && !!document.querySelector('#om-releases [data-om-track-keys]') && !document.querySelector('#om-collection-shuffle').disabled", 'Offline albums/singles or Shuffle did not persist')
        click(js, '#om-tab-downloads')
        wait(js, "document.querySelector('#om-download-playlists').textContent.includes('Offline fixture')", 'The saved user playlist did not persist in Downloads')
        click(js, '#om-tab-collection')
        if not js("(()=>{const saved=JSON.parse(OfflineMusic.library()).tracks.filter(t=>t.state==='saved').map(t=>t.key).sort();"
                  "const shuffle=document.querySelector('#om-collection-shuffle');let keys=[];try{keys=JSON.parse(shuffle.dataset.omTrackKeys||'[]').sort()}catch{};"
                  "return saved.length===2&&JSON.stringify(saved)===JSON.stringify(keys)&&!shuffle.disabled})()"):
            raise RuntimeError('Collection Shuffle did not include every exact saved recording')
        click(js, '#om-collection-shuffle')
        wait(js, "(()=>{const p=JSON.parse(OfflineMusic.player()),keys=JSON.parse(document.querySelector('#om-collection-shuffle').dataset.omTrackKeys||'[]');return keys.includes(p.key)&&p.playing})()",
             'Collection Shuffle did not play a saved recording')
        click(js, '#om-mini-stop')
        wait(js, "!JSON.parse(OfflineMusic.player()).key", 'Mini-player Stop did not stop shuffled playback')
        for track in pending:
            check_cold_seek(js, track, TRACKS[track['title']][1])
        click(js, '#om-now')
        click(js, '#om-stop')
        wait(js, "!JSON.parse(OfflineMusic.player()).key", 'Stop did not clear the local player')
        click(js, '#om-tab-find')
        wait(js, "!!musicAlbumCatalogV63?.byId.get('1752214909')", 'The included album catalogue was not available offline')
        js("(()=>{const catalog=musicAlbumCatalogV63,album=catalog.byId.get('1752214909');"
           "document.querySelector('#musicSearchPane').hidden=false;renderMusicAlbumDetailV63(album,catalog)})()")
        wait(js, '!!document.querySelector(\'.music-album-detail-v63 [data-album-download-v63]\')', 'Offline album detail did not open')
        selector = '.music-album-detail-v63 [data-album-download-v63]'
        if js(f'document.querySelector({json.dumps(selector)}).textContent') != 'Queue missing':
            raise RuntimeError('Partial album did not offer Queue missing')
        click(js, '[data-album-play-v63]')
        wait(js, f"JSON.parse(OfflineMusic.player()).key==='{complete['key']}' && JSON.parse(OfflineMusic.player()).playing", 'Partial album did not play its only saved song')
        click(js, selector)
        remaining = [t['title'] for t in entries(js) if t['state'] == 'offline']
        if remaining != [title for title in ordered if title != ESPRESSO]:
            raise RuntimeError(f'Partial album queued the wrong tracks: {remaining}')
        print('::notice::PASS partial album played its saved recording and queued exactly the remaining tracks')
    music_log = p11.adb('logcat', '-d', '-s', 'BlackBoxMusic')
    if 'helper ready, resolve' in music_log:
        raise RuntimeError('Cold offline listening unexpectedly started a download resolution')
    print('::notice::PASS cold offline listening did not start a download resolution (local search warm-up is allowed)')
    check_background()
    with page() as js:
        open_music(js)
        check_parallel(js, tones[ESPRESSO])
    album_tone = root / 'album-control.m4a'
    p11.run('ffmpeg', '-nostdin', '-v', 'error', '-f', 'lavfi', '-i', 'sine=frequency=960:duration=213',
            '-c:a', 'aac', '-movflags', '+faststart', album_tone, timeout=30)
    check_catalogue_album(album_tone.read_bytes(), 213)
    check_source_memory(tones[ESPRESSO])
    check_fresh_search(tones[ESPRESSO])
    check_provider_refusal()
    with page() as js:
        open_music(js)
        click(js, '#om-tab-downloads')
        if js("!document.querySelector('#om-download-test').hidden || !!OfflineMusic.downloadTestReport()"):
            raise RuntimeError('The regular install collected or exposed diagnostic reports')
    if download_test:
        check_download_test(download_test, tones[ESPRESSO])
    if side_by_side:
        force_stop()
        airplane(True)
        p11.adb('install', side_by_side, timeout=100)
        with page(SIDE_PKG) as js:
            open_music(js)
            if entries(js):
                raise RuntimeError('A separate install shared existing private Collection data')
        with page() as js:
            open_music(js)
            for track in pending:
                verify_bytes(track, tones[track['title']])
        print('::notice::PASS separate install opened the Offline app and left the original Collection intact')


def online_search_trial(apk, package=SIDE_PKG):
    """Exercise online-only song and artist searches in the actual offline-download app."""
    p11.adb('install', '-r', apk, timeout=100)
    airplane(False)
    try:
        with page(package) as js:
            open_music(js)
            wait(js, 'JSON.parse(OfflineMusic.library()).connected===true', 'No Android Internet transport for online Find')
            click(js, '#om-tab-find')
            if not js("document.querySelector('#viewMusic .music-hero-meta-v47').textContent.includes('Online · YouTube Music source')"):
                raise RuntimeError('Connected Find did not advertise online YouTube Music search')
            js("(()=>{window.__onlineMusicSearchCalls=[];const request=window.bbxAndroidRequest;"
               "window.bbxAndroidRequest=(...args)=>{const path=String(args[0]);"
               "if(path.startsWith('/api/mobile/music-search'))window.__onlineMusicSearchCalls.push(path);"
               "return request(...args)};return true})()")

            query(js, 'Blinding Lights The Weeknd', submit=False)
            instant_hit = wait(js, "(()=>{const panel=document.querySelector('#musicInstantV76');"
                             "const rows=[...(panel?.querySelectorAll('[data-kind=\"song\"]')||[])];"
                             "return !panel?.hidden && panel.textContent.includes('Live YouTube Music results')"
                             " && rows.some(row=>/blinding lights/i.test(row._hit?.track?.title||'')"
                             " && /^[A-Za-z0-9_-]{11}$/.test(row._hit?.track?.sourceId||''))})()",
                         'Online instant Find did not return a source-ID-backed Blinding Lights result', 75)
            click(js, '#musicGo')
            hit = wait(js, "(()=>{const cards=[...document.querySelectorAll('#musicTorrGrid .music-result-v47')];"
                          "const card=cards.find(item=>/blinding lights/i.test(item._omTrack?.title||'')"
                          " && /the weeknd/i.test(item._omTrack?.artist||'')"
                          " && /^[A-Za-z0-9_-]{11}$/.test(item._omTrack?.source||''));"
                          "return card && cards.every(item=>/^[A-Za-z0-9_-]{11}$/.test(item._omTrack?.source||''))"
                          " ? {title:card._omTrack.title,artist:card._omTrack.artist,source:card._omTrack.source,"
                          "ref:card._omTrack.ref}:null})()",
                      'Submitted online Find did not retain the selected YouTube Music source ID', 75,
                      accept=lambda value: isinstance(value, dict) and bool(value.get('source')))
            if hit['ref'] != f"youtube:{hit['source']}":
                raise RuntimeError('Online Find changed the source identity after rendering results')
            print(f"::notice::PASS live online song search: {hit['title']} by {hit['artist']} [{hit['source']}]")

            query(js, 'Taylor Swift')
            artist_hit = wait(js, "(()=>{const cards=[...document.querySelectorAll('#musicTorrGrid .music-result-v47')];"
                                "const card=cards.find(item=>/taylor swift/i.test(item._omTrack?.artist||'')"
                                " && /^[A-Za-z0-9_-]{11}$/.test(item._omTrack?.source||''));"
                                "return card && cards.every(item=>/^[A-Za-z0-9_-]{11}$/.test(item._omTrack?.source||''))"
                                " ? {title:card._omTrack.title,artist:card._omTrack.artist,source:card._omTrack.source}:null})()",
                            'Online artist search did not return source-ID-backed Taylor Swift songs', 75,
                            accept=lambda value: isinstance(value, dict) and bool(value.get('source')))
            print(f"::notice::PASS live online artist search: {artist_hit['title']} by {artist_hit['artist']} [{artist_hit['source']}]")

            query(js, 'Firm and strong')
            state = wait(js, "(()=>{const button=document.querySelector('#musicGo');"
                             "const message=document.querySelector('#musicMsg')?.textContent||'';"
                             "return button && !button.disabled && !/Searching/i.test(message)"
                             " ? {message,results:[...document.querySelectorAll('#musicTorrGrid .music-result-v47')]"
                             ".map(card=>({title:card._omTrack?.title,artist:card._omTrack?.artist,source:card._omTrack?.source}))}:null})()",
                         'The requested Firm and strong query did not finish through the online source', 75,
                         accept=lambda value: isinstance(value, dict))
            if not re.search(r'YouTube Music result|No YouTube Music matches', state['message'], re.I):
                raise RuntimeError(f"YouTube Music did not complete the Firm and strong search: {state['message']}")
            if any(not re.fullmatch(r'[A-Za-z0-9_-]{11}', str(row.get('source') or '')) for row in state['results']):
                raise RuntimeError('Online Firm and strong results included local rows without YouTube Music source IDs')
            if not state['results'] or not any(re.search(r'\b(firm|strong|foundation)\b',
                    f"{row.get('title', '')} {row.get('artist', '')}", re.I) for row in state['results']):
                raise RuntimeError(f"The live source did not find a relevant Firm and strong result: {state['results'][:5]}")
            print(f"::notice::Online source response for Firm and strong: {state['message']} · {state['results'][:5]}")
            expected_queries = {'Blinding Lights The Weeknd', 'Taylor Swift', 'Firm and strong'}
            requested_queries = {parse_qs(urlsplit(path).query).get('q', [''])[0]
                                 for path in js('window.__onlineMusicSearchCalls')}
            if not expected_queries.issubset(requested_queries):
                raise RuntimeError(f'Find did not request every live YouTube Music query: {sorted(requested_queries)}')

            airplane(True)
            wait(js, "(()=>{const data=JSON.parse(OfflineMusic.library());"
                     "return data.connected===false && document.querySelector('#viewMusic .music-hero-meta-v47')"
                     "?.textContent.includes('Offline · saved downloads only')})()",
                 'Search did not switch to saved-only mode after disconnecting')
            with tempfile.TemporaryDirectory() as directory:
                tone_path = Path(directory) / 'offline-search-fixture.m4a'
                p11.run('ffmpeg', '-nostdin', '-v', 'error', '-f', 'lavfi', '-i',
                        f'sine=frequency=880:duration={TRACKS[ESPRESSO][1]}', '-c:a', 'aac',
                        '-movflags', '+faststart', tone_path, timeout=30)
                check_find(js, tone_path.read_bytes(), package)
    finally:
        airplane(True)


def live_search_trial(apk, package=SIDE_PKG):
    """Download a selected YouTube Music result in offline.resolve and replay it offline."""
    p11.adb('install', '-r', apk, timeout=100)
    airplane(False)
    queued_key = ''
    try:
        with page(package) as js:
            open_music(js)
            wait(js, 'JSON.parse(OfflineMusic.library()).connected===true', 'No Android Internet transport for live Find')
            click(js, '#om-tab-find')
            query(js, 'Blinding Lights The Weeknd', submit=False)
            wait(js, "(()=>{const panel=document.querySelector('#musicInstantV76');"
                     "return !!panel && !panel.hidden && /Blinding Lights/i.test(panel.textContent)"
                     " && /The Weeknd/i.test(panel.textContent)})()",
                 'Instant Find did not show the live Blinding Lights result for The Weeknd', 75)
            click(js, '#musicGo')
            search_hit = "(()=>{const cards=[...document.querySelectorAll('#musicTorrGrid .music-result-v47')];"
            search_hit += "const matches=cards.filter(item=>/the weeknd/i.test(item.textContent)"
            search_hit += " && /blinding lights/i.test(item._omTrack?.title||'')"
            search_hit += " && /^[A-Za-z0-9_-]{11}$/.test(item._omTrack?.source||''));"
            search_hit += "const card=matches[0];"
            search_hit += "return card?{title:card._omTrack.title,artist:card._omTrack.artist,source:card._omTrack.source,"
            search_hit += "ref:card._omTrack.ref}:null})()"
            hit = wait(js, "(()=>{const note=document.querySelector('#musicTorrGrid .music-provider-note-v63');"
                          "return !!note?.textContent.includes('YouTube Music matches') && "
                          "!!(document.querySelector('#musicSearchMeta')?.textContent||'').match(/The Weeknd/i) && "
                          + search_hit + "})()",
                       'YouTube Music did not return a source-ID-backed Blinding Lights result for The Weeknd', 75,
                       accept=lambda value: isinstance(value, dict) and bool(value.get('source')))
            expected = f'youtube:{hit["source"]}'
            if hit['ref'] != expected or not re.fullmatch(r'[A-Za-z0-9_-]{11}', hit['source']):
                raise RuntimeError('The selected YouTube Music result did not retain its exact source ID')

            click_result = js("(()=>{const card=[...document.querySelectorAll('#musicTorrGrid .music-result-v47')]"
                              f".find(item=>item._omTrack?.ref==={json.dumps(hit['ref'])});"
                              "const add=card?.querySelector('.music-card-add-v61');"
                              "if(!add||add.disabled)return false;add.click();return true})()")
            if not click_result:
                raise RuntimeError('The live search result did not expose its Downloads action')
            row_check = ("(()=>{const r=JSON.parse(OfflineMusic.library()).tracks.find(t=>t.ref==="
                         + json.dumps(hit['ref'])
                         + ");return r?{key:r.key,ref:r.ref,source:r.source,title:r.title,"
                           "artist:r.artist,state:r.state,reason:r.reason}:null})()")
            queued = wait(js, row_check,
                          'The selected online result did not reach the Downloads queue', 12,
                          accept=lambda value: isinstance(value, dict) and bool(value.get('key')))
            queued_key = queued['key']
            if (queued['source'], queued['ref'], queued['title'], queued['artist']) != (
                    hit['source'], hit['ref'], hit['title'], hit['artist']):
                raise RuntimeError('Downloads changed the selected YouTube Music recording')
            completed = wait(js, row_check,
                             'The selected YouTube Music recording did not finish downloading', 300,
                             accept=lambda value: isinstance(value, dict) and value.get('state') in ('saved', 'failed'))
            if completed['state'] != 'saved':
                raise RuntimeError(f"In-app download failed for the selected YouTube Music result ({completed.get('reason') or 'no reason reported'}).")
            if (completed['source'], completed['ref']) != (hit['source'], hit['ref']):
                raise RuntimeError('The downloaded file no longer matches the selected YouTube Music source')
            print(f"::notice::PASS offline.resolve downloaded {hit['title']} by {hit['artist']} from its selected YouTube Music ID")

            stored_path = f'files/offline-music/saved/{queued_key}.m4a'
            saved_bytes = int(p11.adb('shell', 'run-as', package, 'stat', '-c', '%s', stored_path))
            if not 32 <= saved_bytes <= 24 * 1024 * 1024:
                raise RuntimeError('The in-app download did not publish a bounded audio file to Collection')
            airplane(True)
            wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Cold playback test did not disconnect')

        p11.adb('shell', 'am', 'force-stop', package)
        with page(package) as js:
            open_music(js)
            wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Restarted playback test unexpectedly has Internet')
            restored = wait(js, "(()=>{const r=JSON.parse(OfflineMusic.library()).tracks.find(t=>t.key==="
                           + json.dumps(queued_key)
                           + ");return r?{ref:r.ref,source:r.source,state:r.state}:null})()",
                           'Downloaded YouTube Music recording did not survive an app restart', 12,
                           accept=lambda value: isinstance(value, dict) and value.get('state') == 'saved')
            if (restored['source'], restored['ref']) != (hit['source'], hit['ref']):
                raise RuntimeError('The restored offline recording lost its exact YouTube Music identity')
            play_collection_track(js, completed)
            player_check = ("(()=>{const p=JSON.parse(OfflineMusic.player());return p.key==="
                            + json.dumps(queued_key) + " && p.playing && p.position>700})()")
            wait(js, player_check, 'The downloaded YouTube Music result did not play after restart in airplane mode', 30)
            click(js, '#om-stop')
            wait(js, '!JSON.parse(OfflineMusic.player()).key', 'Stop did not clear offline playback')
            click(js, '#om-tab-find')
            query(js, f"{hit['title']} {hit['artist']}")
            wait(js, "(()=>{const message=document.querySelector('#musicMsg')?.textContent||'';"
                     "const cards=[...document.querySelectorAll('#musicTorrGrid .music-result-v47')];"
                     "return /saved song.*available offline/i.test(message) && cards.some(card=>"
                     "card._omTrack?.savedKey && new RegExp(" + json.dumps(re.escape(hit['title'])) + ", 'i').test(card._omTrack?.title||''))})()",
                 'Offline Find did not find the exact recording saved from the live online result', 20)
            if js("JSON.parse(OfflineMusic.library()).connected!==false"):
                raise RuntimeError('Offline saved-result search ran with an Internet connection')
            query(js, 'Joro Wizkid')
            wait(js, "(()=>{const message=document.querySelector('#musicMsg')?.textContent||'';"
                     "return /No downloaded songs match/.test(message) && "
                     "![...document.querySelectorAll('#musicTorrGrid .music-result-v47')].some(card=>/joro/i.test(card.textContent))})()",
                 'Offline Find substituted the included catalogue for a song not saved on this device', 20)
            print('::notice::PASS live online result was saved, survived restart, played offline, and was searchable only from Downloads')
    finally:
        airplane(True)


def live_trial(apk):
    """One cold request from the original Find. A refusal is a result, not a retry trigger."""
    title = 'Goodness of God (Live)'
    p11.adb('install', apk, timeout=100)
    p11.adb('shell', 'run-as', PKG, 'mkdir', '-p', 'files/offline-music')
    p11.adb('shell', 'run-as', PKG, 'touch', 'files/offline-music/provider-probe')
    airplane(False)
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===true', 'No Android Internet transport for live trial')
        click(js, '#om-tab-find')
        chip = '#musicGenreChips button[title="Open 30 Gospel & Inspirational picks"]'
        wait(js, f'!!document.querySelector({json.dumps(chip)})', 'Original Gospel shelf missing')
        click(js, chip)
        queue = f'#viewMusicGenre [data-genre-catalog] [aria-label="Queue {title}"]:not(:disabled)'
        wait(js, f'!!document.querySelector({json.dumps(queue)})', 'Reported CeCe Winans row not in Find')
        started = time.monotonic()
        click(js, queue)
        row, = entries(js)
        if (row['ref'], row['title'], row['artist'], row['album'], row['seconds']) != (
                'pick:1550189769', title, 'CeCe Winans', 'Believe For It', 298):
            raise RuntimeError('The live trial did not select the original catalogue recording')
        first_byte = None

        def finished(status):
            nonlocal first_byte
            if first_byte is None and status['bytes'] > 0:
                first_byte = time.monotonic() - started
            return status['row']['state'] in ('saved', 'failed')

        completed = wait(js, "(()=>{const r=JSON.parse(OfflineMusic.library()).tracks[0];"
                             "return {row:r,bytes:JSON.parse(OfflineMusic.progress())[r.key]?.received||0}})()",
                         'Live catalogue transfer did not finish within the helper budget', 265, finished)['row']
        elapsed = time.monotonic() - started
        if completed['state'] != 'saved':
            log = p11.adb('logcat', '-d', '-s', 'BlackBoxMusic')
            probe = '\n'.join(l.split('BBX_PUBLIC_PROBE:', 1)[1] for l in log.splitlines() if 'BBX_PUBLIC_PROBE:' in l)
            raise RuntimeError(f"Live provider trial: {title} not saved after {elapsed:.1f}s ({completed['reason']}). "
                               f"No fallback. Publisher sample: {probe[:620] or 'No metadata.'}")
        print(f'::notice::Live provider file verified after {elapsed:.1f}s' +
              (f'; first observed bytes after {first_byte:.1f}s' if first_byte is not None else ''))
    force_stop()
    airplane(True)
    with page() as js:
        open_music(js)
        wait(js, 'JSON.parse(OfflineMusic.library()).connected===false', 'Live playback check is not offline')
        wait(js, "!!document.querySelector('#om-releases')", 'Live recording did not survive restart')
        play_collection_track(js, row)
        wait(js, f"(()=>{{const p=JSON.parse(OfflineMusic.player());return p.key==='{row['key']}' && p.playing && p.position>700}})()",
             'The live recording did not play offline')
        print('::notice::PASS real catalogue lookup, verified save, and cold offline playback of Goodness of God (Live)')


if __name__ == '__main__':
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument('apk', type=Path)
    mode = args.add_mutually_exclusive_group()
    mode.add_argument('--live', action='store_true')
    mode.add_argument('--online-search', action='store_true', help='Verify live online song/artist search and saved-only offline Find')
    mode.add_argument('--live-search', action='store_true', help='Verify live selected-ID download, restart playback, and saved-only offline Find')
    mode.add_argument('--upgrade-from', type=Path, help='1.5.4 debug APK signed with the same test key')
    sibling = args.add_mutually_exclusive_group()
    sibling.add_argument('--side-by-side', type=Path, help='x86 sibling of the separately installable release')
    sibling.add_argument('--download-test', type=Path, help='x86 sibling of the separate Download Test APK')
    request = args.parse_args()
    try:
        if request.online_search:
            online_search_trial(request.apk)
        elif request.live_search:
            live_search_trial(request.apk)
        elif request.live:
            live_trial(request.apk)
        else:
            with tempfile.TemporaryDirectory() as directory:
                smoke(request.apk, Path(directory), request.upgrade_from, request.side_by_side, request.download_test)
    except Exception as error:
        print('::error::' + p11.diagnostic(str(error)).replace('\n', ' / '))
        raise
    finally:
        print(p11.adb('logcat', '-d', '-s', 'BlackBoxOfflineMusic', 'BlackBoxMusic', 'AndroidRuntime', 'chromium', check=False)[-8500:])
