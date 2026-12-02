#!/usr/bin/env node
'use strict';
/*
 * Deterministic integration tests of the current published HTML, not a copied JS source.
 * Run: npm --prefix tests test -- [optional HTML path]
 * No frontend changes, private-function exports, browser, device, or real network.
 */
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
function dependency(name) { return require(name); }
const acorn = dependency('acorn');
const { JSDOM, VirtualConsole } = dependency('jsdom');
const htmlPath = path.resolve(process.argv[2] || path.join(__dirname, '..', 'index.html'));
const html = fs.readFileSync(htmlPath, 'utf8');
const hash = crypto.createHash('sha256').update(html).digest('hex');
const realDate = Date;
const tests = [];
const live = new Set();
function test(name, fn) { tests.push({ name, fn }); }
const defaults = { Fajr: '05:10', Sunrise: '06:40', Dhuhr: '12:20', Asr: '15:30', Maghrib: '18:00', Isha: '19:30' };
const sources = [
  'https://server12.mp3quran.net/maher/002.mp3',
  'https://server11.mp3quran.net/yasser/002.mp3',
  'https://server6.mp3quran.net/akdr/002.mp3',
  'https://server8.mp3quran.net/afs/002.mp3'
];
function day(key, timings) {
  const [year, month, d] = key.split('-');
  return {
    timings: Object.assign({}, defaults, timings),
    date: {
      gregorian: { year, month: { number: Number(month) }, day: d },
      hijri: { weekday: { ar: 'الأربعاء' }, day: '22', month: { ar: 'جمادى الآخرة' }, year: '1448' }
    }
  };
}
function cached(...days) {
  return { madinah_calendar_v2: JSON.stringify({ version: 2, days: Object.fromEntries(days.map(d => [d.date.gregorian.year + '-' + String(d.date.gregorian.month.number).padStart(2, '0') + '-' + d.date.gregorian.day, d])) }) };
}
function schedule(start, end) { return { sched_enabled: 'true', sched_start: String(start), sched_end: String(end) }; }
function harness(options = {}) {
  let now = realDate.parse(options.now || '2026-12-02T09:00:00Z');
  assert(Number.isFinite(now), 'harness date must be explicit UTC');
  let nextTimer = 1;
  const timers = new Map();
  const errors = [];
  const requests = [];
  const storage = Object.assign({}, options.storage);
  const bridge = { schedule: [], wake: [], sleep: [] };
  const media = { plays: [], pauses: [], loads: [], pending: [], paused: true, currentTime: 0, readyState: 4, duration: 7200, ended: false, error: null };
  const virtualConsole = new VirtualConsole();
  virtualConsole.on('jsdomError', e => errors.push(e.detail || e));
  function installTimer(callback, delay, interval, args) {
    assert.equal(typeof callback, 'function', 'captured timers must be functions, not evaluated strings');
    const id = nextTimer++;
    timers.set(id, { id, callback, delay: Number(delay) || 0, due: now + (Number(delay) || 0), interval, args });
    return id;
  }
  const dom = new JSDOM(html, {
    url: 'https://madinah-tv.test/',
    runScripts: 'dangerously',
    pretendToBeVisual: true,
    virtualConsole,
    // No resources loader: external images, scripts and media cannot access the network.
    beforeParse(window) {
      function ControlledDate(...args) {
        if (!new.target) return new realDate(now).toString();
        return args.length ? new realDate(...args) : new realDate(now);
      }
      ControlledDate.prototype = realDate.prototype;
      ControlledDate.now = () => now;
      ControlledDate.UTC = realDate.UTC;
      ControlledDate.parse = realDate.parse;
      window.Date = ControlledDate;
      window.setTimeout = (f, ms, ...args) => installTimer(f, ms, false, args);
      window.setInterval = (f, ms, ...args) => installTimer(f, ms, true, args);
      window.clearTimeout = window.clearInterval = id => timers.delete(id);
      Object.defineProperty(window.navigator, 'onLine', { configurable: true, value: options.online !== false });
      const fakeStorage = {
        getItem(key) { if (options.storageUnavailable) throw new Error('Storage unavailable'); return Object.prototype.hasOwnProperty.call(storage, key) ? String(storage[key]) : null; },
        setItem(key, value) { if (options.storageUnavailable) throw new Error('Storage unavailable'); storage[key] = String(value); },
        removeItem(key) { if (options.storageUnavailable) throw new Error('Storage unavailable'); delete storage[key]; },
        clear() { for (const key of Object.keys(storage)) delete storage[key]; }
      };
      Object.defineProperty(window, 'localStorage', { configurable: true, value: fakeStorage });
      window.AndroidBridge = {
        setSchedule(enabled, start, end) { bridge.schedule.push([enabled, start, end]); },
        sleepScreen() { bridge.sleep.push(now); },
        wakeScreen() { bridge.wake.push(now); }
      };
      class FakeXHR {
        constructor() { this.readyState = 0; this.status = 0; this.responseText = ''; }
        open(method, url, async) { this.method = method; this.url = url; this.async = async; this.readyState = 1; }
        send() { requests.push(this); }
        respond(body, status = 200) {
          this.status = status;
          this.responseText = typeof body === 'string' ? body : JSON.stringify(body);
          this.readyState = 4;
          if (this.onreadystatechange) this.onreadystatechange();
        }
        fail(kind = 'onerror') { if (this[kind]) this[kind](new window.Event('error')); }
        abort() { this.fail('onabort'); }
      }
      window.XMLHttpRequest = FakeXHR;
      window.fetch = () => { throw new Error('Unexpected fetch: all networking must use captured XHR'); };
      const prototype = window.HTMLMediaElement.prototype;
      for (const prop of ['paused', 'currentTime', 'readyState', 'duration', 'ended', 'error']) {
        Object.defineProperty(prototype, prop, {
          configurable: true,
          get() { return media[prop]; },
          set(value) { media[prop] = value; }
        });
      }
      prototype.play = function () {
        media.plays.push({ at: now, src: this.src });
        if (options.playMode === 'throw') { const e = new Error('Autoplay denied'); e.name = 'NotAllowedError'; throw e; }
        media.paused = false;
        if (options.playMode === 'promise') {
          return new Promise((resolve, reject) => media.pending.push({ resolve, reject }));
        }
        return undefined; // Android 4.4/KitKat path is the default.
      };
      prototype.pause = function () { media.pauses.push(now); media.paused = true; };
      prototype.load = function () {
        media.loads.push(now);
        media.paused = true; media.currentTime = 0; media.error = null; media.ended = false;
      };
    }
  });
  const w = dom.window;
  const h = {
    dom, w, timers, requests, storage, bridge, media, errors,
    now: () => now,
    el: id => w.document.getElementById(id),
    text: id => w.document.getElementById(id).textContent,
    emit(id, type) { w.document.getElementById(id).dispatchEvent(new w.Event(type, { bubbles: true })); },
    click(id) { w.document.getElementById(id).click(); },
    change(id, value) { h.el(id).value = String(value); h.emit(id, 'change'); },
    playing() { h.emit('quran-player', 'playing'); },
    progress(position) { media.currentTime = position; h.emit('quran-player', 'timeupdate'); },
    runTimer(delay) {
      const selected = Array.from(timers.values()).filter(t => t.interval && t.delay === delay);
      assert.equal(selected.length, 1, 'expected exactly one interval for ' + delay + 'ms');
      selected[0].callback(...selected[0].args);
    },
    at(utc) { now = realDate.parse(utc); assert(Number.isFinite(now)); h.runTimer(1000); },
    advance(ms) {
      const target = now + ms;
      let iterations = 0;
      while (true) {
        const t = Array.from(timers.values()).filter(t => t.due <= target).sort((a, b) => a.due - b.due || a.id - b.id)[0];
        if (!t) break;
        assert(++iterations < 100000, 'timer execution must be bounded');
        now = t.due;
        if (t.interval) t.due += Math.max(t.delay, 1); else timers.delete(t.id);
        t.callback(...t.args);
      }
      now = target;
    },
    boot() { h.advance(1500); if (media.plays.length && options.playMode !== 'promise' && options.playMode !== 'throw') h.playing(); return h; },
    prayerRequests() { return requests.filter(r => r.url.includes('api.aladhan.com')); },
    currentRequest(month = '/2026/12?') { const found = h.prayerRequests().find(r => r.url.includes(month)); assert(found, 'missing captured calendar request for ' + month); return found; },
    awake() { assert.equal(h.el('sleep-overlay').style.display, 'none'); assert.equal(media.paused, false, 'audio should be active'); },
    sleeping() { assert.equal(h.el('sleep-overlay').style.display, 'flex'); assert.equal(media.paused, true, 'audio must be paused while asleep'); },
    clean() { assert.deepEqual(errors.map(e => String(e.message || e)), [], 'uncaught application/jsdom errors'); },
    close() { live.delete(h); dom.window.close(); }
  };
  live.add(h);
  return h;
}
function done(h) { h.clean(); h.close(); }

test('Published source: exactly one inline script, no external/duplicate JS, ES5 parse', () => {
  const d = new JSDOM(html);
  const scripts = Array.from(d.window.document.querySelectorAll('script'));
  assert.equal(scripts.length, 1, 'published frontend must have one authoritative script');
  assert.equal(scripts[0].hasAttribute('src'), false);
  acorn.parse(scripts[0].textContent, { ecmaVersion: 5, sourceType: 'script' });
  for (const el of d.window.document.querySelectorAll('*')) {
    for (const a of el.attributes) if (/^on/i.test(a.name)) acorn.parse('(function(event){' + a.value + '\n})', { ecmaVersion: 5 });
  }
  d.window.close();
});

test('Default schedule is 24h, KitKat undefined play works and playing event updates UI', () => {
  const h = harness({ now: '2026-12-01T23:00:00Z' }).boot();
  h.awake();
  assert.deepEqual(h.bridge.schedule[0], [false, 7, 21]);
  assert(h.text('net-pill').includes('24'));
  assert(h.el('toggle-audio').classList.contains('playing'));
  assert.equal(h.media.plays.length, 1);
  assert.equal(h.el('quran-player').src, sources[0]);
  h.at('2026-12-02T20:00:00Z'); h.runTimer(15000); h.awake(); done(h);
});

test('Same start/end hour means 24h even when scheduling is enabled', () => {
  const h = harness({ now: '2026-12-02T20:30:00Z', storage: schedule(7, 7) }).boot();
  h.awake(); assert.deepEqual(h.bridge.schedule[0], [true, 7, 7]);
  h.at('2026-12-03T03:59:00Z'); h.awake(); done(h);
});

for (const timezone of ['UTC', 'America/Los_Angeles', 'Asia/Tokyo']) {
  test('Normal schedule boundaries use Madinah UTC+3, OS timezone=' + timezone, () => {
    const original = process.env.TZ;
    process.env.TZ = timezone;
    try {
      const h = harness({ now: '2026-12-02T03:59:59Z', storage: schedule(7, 21) }).boot();
      // Boot has crossed 07:00 Madinah; start is inclusive.
      h.awake();
      h.at('2026-12-02T03:59:59Z'); h.sleeping();
      h.at('2026-12-02T04:00:00Z'); h.awake();
      h.at('2026-12-02T17:59:59Z'); h.awake();
      h.at('2026-12-02T18:00:00Z'); h.sleeping();
      assert.equal(h.text('clock-digits'), '09:00:00');
      assert.equal(h.text('clock-ampm'), 'م'); done(h);
    } finally { if (original === undefined) delete process.env.TZ; else process.env.TZ = original; }
  });
}

test('Overnight 21–07 schedule: inclusive start, exclusive end, awake across midnight', () => {
  const h = harness({ now: '2026-12-02T17:59:50Z', storage: schedule(21, 7) }).boot();
  h.sleeping();
  h.at('2026-12-02T18:00:00Z'); h.awake();
  h.at('2026-12-02T21:00:00Z'); h.awake();
  h.at('2026-12-03T03:59:59Z'); h.awake();
  h.at('2026-12-03T04:00:00Z'); h.sleeping(); done(h);
});

test('UI schedule edits persist values and synchronize native bridge', () => {
  const h = harness().boot();
  h.change('start-hour', 13); h.change('end-hour', 20); h.click('toggle-schedule');
  h.sleeping(); assert.deepEqual(h.bridge.schedule.at(-1), [true, 13, 20]);
  assert.equal(h.storage.sched_enabled, 'true'); assert.equal(h.storage.sched_start, '13'); assert.equal(h.storage.sched_end, '20');
  h.click('toggle-schedule'); h.awake(); assert.deepEqual(h.bridge.schedule.at(-1), [false, 13, 20]); done(h);
});

test('Before 2025: screen/audio fail open, stale cache cannot trigger adhan/countdown/API', () => {
  const h = harness({ now: '2014-01-01T00:00:00Z', storage: Object.assign(cached(day('2026-12-02')), schedule(7, 21)) }).boot();
  h.awake(); assert.equal(h.prayerRequests().length, 0);
  assert.equal(h.el('adhan-banner').style.display, 'none');
  assert.equal(h.text('countdown-digits'), '--:--:--');
  assert(h.text('cache-warning').includes('ساعة'));
  assert.equal(h.bridge.sleep.length, 0); done(h);
});

test('User pause survives watchdog, online, visibility and sleep/wake transitions', () => {
  const h = harness().boot(); h.click('toggle-audio');
  const plays = h.media.plays.length;
  h.advance(180000); h.w.dispatchEvent(new h.w.Event('online'));
  h.w.document.dispatchEvent(new h.w.Event('visibilitychange'));
  h.change('start-hour', 13); h.change('end-hour', 20); h.click('toggle-schedule'); h.sleeping();
  h.click('sleep-overlay');
  assert.equal(h.el('sleep-overlay').style.display, 'none');
  assert.equal(h.media.paused, true); assert.equal(h.media.plays.length, plays);
  h.click('toggle-audio'); assert.equal(h.media.paused, false); done(h);
});

test('Visual adhan at every prayer never pauses or restarts ongoing Quran', () => {
  const h = harness({ storage: cached(day('2026-12-02'), day('2026-12-03')) }).boot();
  const pauseCount = h.media.pauses.length, playCount = h.media.plays.length;
  for (const [name, clock] of Object.entries(defaults).filter(([name]) => name !== 'Sunrise')) {
    const [hh, mm] = clock.split(':').map(Number);
    h.at(new realDate(realDate.UTC(2026, 11, 2, hh - 3, mm)).toISOString());
    assert.equal(h.el('adhan-banner').style.display, 'block', 'banner for ' + name);
    assert.equal(h.media.pauses.length, pauseCount, 'visual adhan must not pause');
    assert.equal(h.media.plays.length, playCount, 'visual adhan must not restart');
  }
  h.at('2026-12-02T16:32:00Z'); assert.equal(h.el('adhan-banner').style.display, 'none'); done(h);
});

test('Sunrise is display-only, not an adhan or next prayer', () => {
  const h = harness({ now: '2026-12-02T03:00:00Z', storage: cached(day('2026-12-02')) }).boot();
  assert(h.text('next-prayer-label').includes('الظهر'));
  assert.equal(h.el('card-Sunrise').classList.contains('next-prayer'), false);
  h.at('2026-12-02T03:40:00Z');
  assert.equal(h.el('adhan-banner').style.display, 'none');
  assert(h.text('next-prayer-label').includes('الظهر')); done(h);
});

test('After Isha tomorrow Fajr uses actual tomorrow cache, not today Fajr', () => {
  const h = harness({ now: '2026-12-02T17:00:00Z', storage: cached(day('2026-12-02', { Fajr: '05:10' }), day('2026-12-03', { Fajr: '05:37' })) }).boot();
  h.at('2026-12-02T17:00:00Z');
  assert.equal(h.text('countdown-digits'), '09:37:00');
  assert(h.el('card-Fajr').classList.contains('next-prayer')); done(h);
});

test('Missing tomorrow Fajr is unknown, never extrapolated from today', () => {
  const h = harness({ now: '2026-12-02T17:00:00Z', storage: cached(day('2026-12-02')) }).boot();
  assert.equal(h.text('countdown-digits'), '--:--:--');
  assert(h.text('next-prayer-label').includes('الغد')); done(h);
});

for (const mode of ['versioned', 'legacy']) {
  test('Dated stale ' + mode + ' cache displays its date but never alarms/counts down', () => {
    const stale = day('2026-12-01');
    const storage = mode === 'legacy' ? { madinah_timings: JSON.stringify(stale) } : cached(stale);
    const h = harness({ now: '2026-12-02T02:10:00Z', storage }).boot();
    assert(h.text('cache-warning').includes('2026-12-01'));
    assert.equal(h.text('countdown-digits'), '--:--:--');
    assert.equal(h.el('adhan-banner').style.display, 'none');
    assert.equal(h.w.document.querySelectorAll('.next-prayer').length, 0); done(h);
  });
}

test('Cache date/key mismatch must not promote yesterday to today alarm', () => {
  const storage = { madinah_calendar_v2: JSON.stringify({ version: 2, days: { '2026-12-02': day('2026-12-01') } }) };
  const h = harness({ now: '2026-12-02T02:10:00Z', storage }).boot();
  assert.equal(h.el('adhan-banner').style.display, 'none', 'yesterday date stored under today key is not today');
  assert.equal(h.text('countdown-digits'), '--:--:--'); done(h);
});

test('Tomorrow cache date/key mismatch must not supply tomorrow countdown', () => {
  const storage = cached(day('2026-12-02'));
  const c = JSON.parse(storage.madinah_calendar_v2); c.days['2026-12-03'] = day('2026-12-01', { Fajr: '05:37' }); storage.madinah_calendar_v2 = JSON.stringify(c);
  const h = harness({ now: '2026-12-02T17:00:00Z', storage }).boot();
  assert.equal(h.text('countdown-digits'), '--:--:--', 'actual tomorrow date must match its key'); done(h);
});

test('Malformed localStorage JSON and invalid settings do not crash', () => {
  const h = harness({ storage: { madinah_calendar_v2: '{broken', madinah_timings: 'not JSON', sched_enabled: '{bad}', sched_start: '999', sched_end: 'NaN', reciter_url: 'javascript:alert(1)' } }).boot();
  h.awake(); assert.deepEqual(h.bridge.schedule[0], [false, 7, 21]);
  assert.equal(h.el('quran-player').src, sources[0]);
  assert.equal(h.text('countdown-digits'), '--:--:--'); done(h);
});

test('Malformed cache shape and invalid timing data do not crash or trigger alarm', () => {
  const h = harness({ now: '2026-12-02T02:10:00Z', storage: { madinah_calendar_v2: JSON.stringify({ version: 2, days: { '2026-12-02': { date: null, timings: {} } } }), madinah_timings: '[]' } }).boot();
  h.awake(); assert.equal(h.el('adhan-banner').style.display, 'none'); assert.equal(h.text('countdown-digits'), '--:--:--'); done(h);
});

test('localStorage unavailable: playback, scheduling and API-backed cache still work', () => {
  const h = harness({ storageUnavailable: true }).boot(); h.awake();
  assert(h.text('net-pill').includes('التخزين غير متاح'));
  h.currentRequest().respond({ code: 200, data: [day('2026-12-02')] });
  assert.equal(h.text('cache-warning'), ''); assert.notEqual(h.text('countdown-digits'), '--:--:--');
  h.change('start-hour', 13); h.click('toggle-schedule'); h.sleeping();
  h.click('toggle-schedule'); h.awake(); done(h);
});

test('Repair saved Markdown URL-as-label reciter link and save cleaned URL', () => {
  const h = harness({ storage: { reciter_url: '[' + sources[1] + '](' + sources[1] + ')' } }).boot();
  assert.equal(h.el('quran-player').src, sources[1]); assert.equal(h.el('reciter-select').value, sources[1]);
  h.change('end-hour', 20); assert.equal(h.storage.reciter_url, sources[1]); done(h);
});

test('Repair saved ordinary Markdown reciter link using its destination URL', () => {
  const h = harness({ storage: { reciter_url: '[ياسر الدوسري](' + sources[1] + ')' } }).boot();
  assert.equal(h.el('quran-player').src, sources[1], 'known Markdown destination should be repaired, not silently reset'); done(h);
});

test('Unknown or HTTP reciter source falls back to allowlisted HTTPS first reciter', () => {
  for (const reciter_url of ['https://example.com/002.mp3', 'http://server11.mp3quran.net/yasser/002.mp3', '[bad](https://evil.test/002.mp3)', '']) {
    const h = harness({ storage: { reciter_url } }).boot();
    assert.equal(h.el('quran-player').src, sources[0]); done(h);
  }
});

test('Reciter change persists allowlisted source and restarts playback once', () => {
  const h = harness().boot(); const n = h.media.plays.length;
  h.change('reciter-select', sources[3]);
  assert.equal(h.storage.reciter_url, sources[3]); assert.equal(h.el('quran-player').src, sources[3]);
  assert.equal(h.media.plays.length, n + 1); assert.equal(h.media.paused, false); done(h);
});

test('Temporary overlay click wakes exactly five minutes then re-sleeps with bridge', () => {
  const h = harness({ now: '2026-12-02T20:00:00Z', storage: schedule(7, 21) }).boot(); h.sleeping();
  assert.equal(h.bridge.sleep.length, 1);
  const wakeAt = h.now(); h.click('sleep-overlay'); h.awake();
  assert.equal(h.bridge.wake.at(-1), wakeAt);
  h.advance(299999); h.awake();
  h.advance(1001); h.sleeping(); assert.equal(h.bridge.sleep.length, 2); done(h);
});

test('Overlay Enter/Space/DPAD-center keyboard wake is supported', () => {
  for (const keyCode of [13, 32, 23]) {
    const h = harness({ now: '2026-12-02T20:00:00Z', storage: schedule(7, 21) }).boot(); h.sleeping();
    h.el('sleep-overlay').dispatchEvent(new h.w.KeyboardEvent('keydown', { bubbles: true, cancelable: true, keyCode, which: keyCode }));
    h.awake(); done(h);
  }
});

test('Modern play Promise success path updates playing UI without errors', async () => {
  const h = harness({ playMode: 'promise' }).boot(); assert.equal(h.media.pending.length, 1);
  h.media.pending[0].resolve(); await Promise.resolve(); h.playing();
  assert(h.el('toggle-audio').classList.contains('playing')); h.awake(); done(h);
});

test('Modern play Promise rejection uses bounded retry and user-facing autoplay notice', async () => {
  const h = harness({ playMode: 'promise' }).boot();
  const error = new Error('autoplay'); error.name = 'NotAllowedError'; h.media.paused = true;
  h.media.pending[0].reject(error); await Promise.resolve();
  assert(h.text('audio-status-text').includes('مرة واحدة'));
  h.advance(13499); assert.equal(h.media.plays.length, 1, 'no retry before backoff');
  h.advance(15001); assert.equal(h.media.plays.length, 2, 'retry at watchdog after backoff');
  h.media.pending[1].resolve(); await Promise.resolve(); done(h);
});

test('Late play Promise success after user pause cannot resurrect audio', async () => {
  const h = harness({ playMode: 'promise' }).boot(); h.click('toggle-audio');
  assert.equal(h.media.paused, true);
  h.media.pending[0].resolve(); await Promise.resolve();
  assert.equal(h.media.paused, true); assert.equal(h.el('toggle-audio').classList.contains('playing'), false);
  h.advance(30000); assert.equal(h.media.plays.length, 1); done(h);
});

test('KitKat synchronous play exception is contained and retries are not busy loops', () => {
  const h = harness({ playMode: 'throw' }).boot(); assert(h.text('audio-status-text').includes('مرة واحدة'));
  h.advance(13499); assert.equal(h.media.plays.length, 1);
  h.advance(15001); assert.equal(h.media.plays.length, 2); done(h);
});

test('Watchdog stalled progress reloads after >60s, bounded, preserves seek position', () => {
  const h = harness().boot(); h.progress(123);
  h.advance(58500); assert.equal(h.media.loads.length, 0, 'no premature reload');
  h.advance(15000); assert.equal(h.media.loads.length, 1);
  h.emit('quran-player', 'loadedmetadata'); assert.equal(h.media.currentTime, 123, 'restore playback position');
  // Freeze progress even though the player reports unpaused/readyState=4.
  h.advance(240000);
  assert(h.media.loads.length >= 3, 'stalled player should eventually reload again');
  for (let i = 1; i < h.media.loads.length; i++) assert(h.media.loads[i] - h.media.loads[i - 1] > 60000, 'reload spacing bounded above one minute');
  assert(h.media.loads.length <= 5, 'no reload storm'); done(h);
});

test('Watchdog does not reload progressing audio or restart manually paused audio', () => {
  const h = harness().boot();
  for (let i = 1; i <= 12; i++) { h.progress(i * 15); h.advance(15000); }
  assert.equal(h.media.loads.length, 0);
  h.click('toggle-audio'); const n = h.media.plays.length; h.advance(180000);
  assert.equal(h.media.loads.length, 0); assert.equal(h.media.plays.length, n); done(h);
});

test('Media error triggers bounded reload; loadedmetadata rejects invalid resume positions', () => {
  const h = harness().boot(); h.progress(8000); h.media.error = { code: 2 };
  h.emit('quran-player', 'error'); h.advance(73500);
  assert.equal(h.media.loads.length, 1); h.emit('quran-player', 'loadedmetadata');
  assert.equal(h.media.currentTime, 0, 'resume beyond duration must not be restored'); done(h);
});

test('Ended media restarts at position zero when allowed, never when manually paused', () => {
  const h = harness().boot(); const n = h.media.plays.length;
  h.media.currentTime = 7199; h.media.paused = true; h.emit('quran-player', 'ended');
  assert.equal(h.media.currentTime, 0); assert.equal(h.media.plays.length, n + 1);
  h.click('toggle-audio'); const p = h.media.plays.length; h.emit('quran-player', 'ended');
  assert.equal(h.media.plays.length, p); done(h);
});

for (const config of [
  { now: '2026-01-31T20:59:58Z', end: '2026-01-31T21:00:00Z', today: '2026-01-31', tomorrow: '2026-02-01', initial: ['/2026/1?', '/2026/2?'], after: '/2026/3?', label: '1 فبراير 2026', name: 'January to February (zero-based JS month)' },
  { now: '2026-12-31T20:59:58Z', end: '2026-12-31T21:00:00Z', today: '2026-12-31', tomorrow: '2027-01-01', initial: ['/2026/12?', '/2027/1?'], after: '/2027/2?', label: '1 يناير 2027', name: 'December to January (year rollover)' }
]) {
  test('Madinah midnight updates date/cache and correct URLs: ' + config.name, () => {
    const h = harness({ now: config.now, storage: cached(day(config.today, { Fajr: '05:10' }), day(config.tomorrow, { Fajr: '05:37' })) }).boot();
    for (const url of config.initial) assert(h.prayerRequests().some(r => r.url.includes(url)), 'initial month URL ' + url);
    h.at(config.end); assert(h.text('greg-text').includes(config.label));
    assert.equal(h.text('time-Fajr'), '05:37 ص'); assert.equal(h.text('countdown-digits'), '05:37:00');
    assert(h.prayerRequests().some(r => r.url.includes(config.after)), 'new next month requested');
    assert.equal(h.prayerRequests().some(r => /\/0\?/.test(r.url)), false, 'API months are never zero-based'); done(h);
  });
}

test('Current and next calendar requests are HTTPS, method 4, and cached for offline tomorrow', () => {
  const h = harness({ now: '2026-12-31T17:00:00Z' }).boot();
  assert.equal(h.prayerRequests().length, 2, 'startup deduplicates requests');
  for (const request of h.requests) { assert(request.url.startsWith('https://')); assert.equal(request.method, 'GET'); assert.equal(request.async, true); assert.equal(request.timeout, 20000); }
  for (const r of h.prayerRequests()) assert(r.url.includes('city=Madinah&country=Saudi%20Arabia&method=4'));
  h.currentRequest('/2026/12?').respond({ code: 200, data: [day('2026-12-31')] });
  h.currentRequest('/2027/1?').respond({ code: 200, data: [day('2027-01-01', { Fajr: '05:37' })] });
  const cache = JSON.parse(h.storage.madinah_calendar_v2);
  assert(cache.days['2026-12-31']); assert(cache.days['2027-01-01']);
  h.w.dispatchEvent(new h.w.Event('offline')); h.at('2026-12-31T17:00:00Z');
  assert.equal(h.text('countdown-digits'), '09:37:00'); done(h);
});

for (const [name, response] of [
  ['non-200 API code', { code: 500, data: [day('2026-12-02')] }],
  ['non-array data', { code: 200, data: {} }],
  ['missing timings', { code: 200, data: [{ date: day('2026-12-02').date }] }],
  ['incomplete timings', { code: 200, data: [{ date: day('2026-12-02').date, timings: { Fajr: '05:10' } }] }],
  ['invalid clock values', { code: 200, data: [day('2026-12-02', { Fajr: '25:70' })] }],
  ['impossible calendar date', { code: 200, data: [day('2026-12-32')] }],
  ['wrong month', { code: 200, data: [day('2027-01-01')] }],
  ['malformed response JSON', '{bad JSON'],
  ['null response JSON', null]
]) {
  test('Bad API data ignored without crash: ' + name, () => {
    const h = harness().boot(); h.currentRequest().respond(response);
    assert.equal(h.text('cache-warning').includes('انتظار'), true);
    assert.equal(h.text('countdown-digits'), '--:--:--'); assert.equal(h.el('adhan-banner').style.display, 'none');
    assert.equal(h.storage.madinah_calendar_v2, undefined); done(h);
  });
}

test('Mixed API response accepts only valid rows; failure never removes fresh cache', () => {
  const h = harness().boot();
  h.currentRequest().respond({ code: 200, data: [null, {}, day('2026-12-02'), day('2027-01-01'), day('2026-12-03', { Isha: 'bad' })] });
  const c = JSON.parse(h.storage.madinah_calendar_v2); assert.deepEqual(Object.keys(c.days), ['2026-12-02']);
  assert.equal(h.text('cache-warning'), '');
  h.currentRequest('/2027/1?').respond('network error', 503);
  assert.equal(h.text('cache-warning'), ''); assert.notEqual(h.text('countdown-digits'), '--:--:--'); done(h);
});

for (const kind of ['onerror', 'ontimeout', 'onabort']) {
  test('XHR ' + kind + ' is handled and fresh saved cache remains usable', () => {
    const h = harness({ storage: cached(day('2026-12-02')) }).boot();
    h.currentRequest().fail(kind); assert.equal(h.text('cache-warning'), '');
    assert.notEqual(h.text('countdown-digits'), '--:--:--'); done(h);
  });
}

(async () => {
  console.log('Input: ' + htmlPath);
  console.log('SHA256: ' + hash);
  console.log('Environment: Node ' + process.version + ', jsdom 24, fake UTC Date/timers/XHR/media/AndroidBridge; no device/browser/network testing.');
  let passed = 0;
  const failed = [];
  for (const t of tests) {
    try { await t.fn(); passed++; console.log('PASS ' + t.name); }
    catch (error) {
      failed.push({ name: t.name, message: error.message });
      console.log('FAIL ' + t.name + '\n  ' + String(error.stack || error).split('\n').slice(0, 5).join('\n  '));
    } finally { for (const h of Array.from(live)) h.close(); }
  }
  console.log('\nRESULT: ' + passed + ' passed, ' + failed.length + ' failed, ' + tests.length + ' total');
  if (failed.length) console.log('FAILURES_JSON: ' + JSON.stringify(failed));
  process.exitCode = failed.length ? 1 : 0;
})();
