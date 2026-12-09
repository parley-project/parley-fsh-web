(function () {
	'use strict';
	var base = location.pathname.replace(/[^/]*$/, '');
	var csrf = null, ws = null, term = null, fit = null;
	var $ = function (id) { return document.getElementById(id); };

	// ---------------------------------------------------------------- look and feel
	// The theme colours the terminal too: its background is the theme's field colour, its text the field
	// text, its cursor the accent and its selection the theme's. The 16 ANSI colours have a set for dark
	// and one for light backgrounds, chosen by how light the field colour is, so ls colours and errors
	// stay readable on every theme.
	var ANSI_DARK = ['#3b3b3b', '#f4685b', '#7cd66f', '#e5c14a', '#6aa7f0', '#cf86e0', '#56d4d0', '#d8d8d8',
		'#6b6b6b', '#ff8a7d', '#98ee8c', '#f3d86a', '#8bbcff', '#e3a3f0', '#7fe6e2', '#ffffff'];
	var ANSI_LIGHT = ['#1e1e1e', '#b3261e', '#2e7d32', '#8a6d00', '#1f5fbf', '#8e24aa', '#00697c', '#707070',
		'#444444', '#d93025', '#388e3c', '#a07800', '#2f74d0', '#a042c0', '#00838f', '#8a8a8a'];
	var NAMES = ['black', 'red', 'green', 'yellow', 'blue', 'magenta', 'cyan', 'white'];
	var fontSize = 14, lookTheme = null;

	// Font families the user may choose: each a stack that falls back to the next font that is installed.
	var FONTS = {
		'default': 'ui-monospace, SFMono-Regular, Menlo, Consolas, "DejaVu Sans Mono", monospace',
		'menlo': 'Menlo, Monaco, "DejaVu Sans Mono", monospace',
		'consolas': 'Consolas, "Lucida Console", "DejaVu Sans Mono", monospace',
		'dejavu': '"DejaVu Sans Mono", "Bitstream Vera Sans Mono", monospace',
		'courier': '"Courier New", Courier, monospace',
		'lucida': '"Lucida Console", "Lucida Sans Typewriter", monospace'
	};
	var fontFamily = FONTS['default'];

	// How long the shell may sit with no keys before it is closed (the server's most is the limit), and the
	// keep-alive that lets the login follow what the user types.
	var TIMEOUTS = [['15', '15 minutes'], ['30', '30 minutes'], ['60', '1 hour'], ['120', '2 hours'], ['240', '4 hours'], ['480', '8 hours']];
	var timeoutMinutes = 30, lastKey = 0, lastPing = 0, pinger = null;
	var KEEPALIVE_MS = 4 * 60 * 1000;

	function lightness(hex) {
		var n = parseInt(hex.slice(1), 16);
		return (0.2126 * (n >> 16) + 0.7152 * ((n >> 8) & 255) + 0.0722 * (n & 255)) / 255;
	}

	function termTheme() {
		var c = lookTheme ? lookTheme.colors : null;
		if (!c) { return {}; }
		var ansi = lightness(c.field) < 0.5 ? ANSI_DARK : ANSI_LIGHT;
		var t = { background: c.field, foreground: c.fieldText, cursor: c.accent, cursorAccent: c.field,
			selectionBackground: c.selection, selectionForeground: c.selectionText };
		NAMES.forEach(function (n, i) { t[n] = ansi[i]; t['bright' + n.charAt(0).toUpperCase() + n.slice(1)] = ansi[i + 8]; });
		return t;
	}

	function lookChanged() {
		if (!term) { return; }
		term.options.theme = termTheme();
		term.options.fontSize = fontSize;
		term.options.fontFamily = fontFamily;
		fit.fit();
		sendSize();
	}

	var timeoutSetting = { key: 'timeout', label: 'Session timeout', type: 'choice', default: '30',
		options: TIMEOUTS.map(function (t) { return { value: t[0], label: t[1] }; }),
		apply: function (value) { timeoutMinutes = Number(value); sendTimeout(); } };

	/** The idle time the user chose goes to the server (it limits it), when the shell is open and when it is changed. */
	function sendTimeout() {
		if (ws && ws.readyState === WebSocket.OPEN) {
			ws.send(JSON.stringify({ timeout: timeoutMinutes }));
		}
	}

	/** The choices the server allows: not more than its most. */
	function limitTimeouts(session) {
		var most = session && session.maxIdleMinutes;
		if (most) {
			timeoutSetting.options = TIMEOUTS.filter(function (t) { return Number(t[0]) <= most; })
				.map(function (t) { return { value: t[0], label: t[1] }; });
			if (timeoutMinutes > most) { timeoutMinutes = most; }
		}
	}

	/** While the user types the login is kept: a request now and then (typing alone never reaches the server's login). */
	function keepAlive() {
		if (pinger !== null) { return; }
		pinger = setInterval(function () {
			if (lastKey > lastPing) {
				lastPing = Date.now();
				api('session').then(function (r) { return r.json(); }).then(function (j) {
					if (j && j.loggedIn === false) { show(j); }
				}).catch(function () { /* the next one tries again */ });
			}
		}, KEEPALIVE_MS);
	}

	function stopKeepAlive() {
		if (pinger !== null) { clearInterval(pinger); pinger = null; }
	}

	// ---------------------------------------------------------------- key bar (touch devices)
	// A phone's keyboard has no Esc, Tab, Ctrl or arrows: on a touch screen a row of buttons above the
	// keyboard sends them. Ctrl and Alt are sticky: a tap arms the next key, a second tap locks them
	// until it is tapped again. The buttons never take the focus, so the soft keyboard stays open.
	var touch = !!(window.matchMedia && window.matchMedia('(pointer: coarse)').matches) || 'ontouchstart' in window;
	var keyBarOn = true, mods = { ctrl: 0, alt: 0 };   // 0 off, 1 armed for one key, 2 locked
	var KEYS = [['Esc', '\x1b'], ['Tab', '\t'], ['Ctrl', 'ctrl'], ['Alt', 'alt'],
		['←', 'A:D'], ['↓', 'A:B'], ['↑', 'A:A'], ['→', 'A:C'],
		['Home', 'H'], ['End', 'F'], ['PgUp', '5~'], ['PgDn', '6~'],
		['|', '|'], ['~', '~'], ['/', '/'], ['-', '-']];

	function sendText(data) {
		lastKey = Date.now();
		if (ws && ws.readyState === WebSocket.OPEN) { ws.send(new TextEncoder().encode(data)); }
	}

	/** What the armed Ctrl and Alt make of text typed on any keyboard: Ctrl+letter is the control character, Alt adds Esc. */
	function withModifiers(data) {
		if (!mods.ctrl && !mods.alt) { return data; }
		var out = data;
		if (data.length === 1) {
			var c = data.charCodeAt(0);
			if (mods.ctrl) {
				if (c >= 97 && c <= 122) { out = String.fromCharCode(c - 96); }
				else if (c >= 65 && c <= 90) { out = String.fromCharCode(c - 64); }
				else if (c >= 91 && c <= 95) { out = String.fromCharCode(c - 64); }
				else if (c === 32) { out = '\x00'; }
			}
			if (mods.alt) { out = '\x1b' + out; }
		}
		release();
		return out;
	}

	/** Armed modifiers are used up by one key; locked ones stay. */
	function release() {
		var changed = false;
		['ctrl', 'alt'].forEach(function (m) { if (mods[m] === 1) { mods[m] = 0; changed = true; } });
		if (changed) { paintMods(); }
	}

	function paintMods() {
		var bar = $('keybar');
		['ctrl', 'alt'].forEach(function (m) {
			var b = bar.querySelector('[data-mod="' + m + '"]');
			if (b) { b.classList.toggle('armed', mods[m] === 1); b.classList.toggle('locked', mods[m] === 2); }
		});
	}

	/** The bytes a bar key sends, with the modifiers: arrows and the others become xterm's modified sequences. */
	function sequence(code) {
		var mod = 1 + (mods.alt ? 2 : 0) + (mods.ctrl ? 4 : 0);
		if (code.indexOf('A:') === 0) {
			var letter = code.charAt(2), app = term && term.modes && term.modes.applicationCursorKeysMode;
			release();
			return mod > 1 ? '\x1b[1;' + mod + letter : (app ? '\x1bO' : '\x1b[') + letter;
		}
		if (code === 'H' || code === 'F') { release(); return mod > 1 ? '\x1b[1;' + mod + code : '\x1b[' + code; }
		if (code === '5~' || code === '6~') { release(); return mod > 1 ? '\x1b[' + code.charAt(0) + ';' + mod + '~' : '\x1b[' + code; }
		return withModifiers(code);
	}

	function pressKey(code) {
		if (code === 'ctrl' || code === 'alt') {
			mods[code] = (mods[code] + 1) % 3;
			paintMods();
			return;
		}
		sendText(sequence(code));
	}

	function buildKeyBar() {
		var bar = $('keybar');
		KEYS.forEach(function (k) {
			var b = document.createElement('button');
			b.type = 'button';
			b.textContent = k[0];
			if (k[1] === 'ctrl' || k[1] === 'alt') { b.dataset.mod = k[1]; }
			var timer = null, repeat = null;
			var repeating = k[1].indexOf('A:') === 0;
			function stop() { clearTimeout(timer); clearInterval(repeat); timer = repeat = null; }
			b.addEventListener('pointerdown', function (e) {
				e.preventDefault();          // the terminal keeps the focus, so the soft keyboard stays
				pressKey(k[1]);
				if (repeating) {
					timer = setTimeout(function () { repeat = setInterval(function () { pressKey(k[1]); }, 70); }, 400);
				}
			});
			['pointerup', 'pointercancel', 'pointerleave'].forEach(function (n) { b.addEventListener(n, stop); });
			b.addEventListener('contextmenu', function (e) { e.preventDefault(); });
			bar.appendChild(b);
		});
	}

	function showKeyBar() {
		$('keybar').hidden = !(touch && keyBarOn);
		fitViewport();
	}

	/** The soft keyboard covers part of the page: the shell takes the height that is left, so the bar stays above it. */
	function fitViewport() {
		var vv = window.visualViewport;
		if (!touch || !vv) { return; }
		$('shell').style.height = vv.height + 'px';
		window.scrollTo(0, 0);
		if (term) { sendSize(); }
	}

	if (window.visualViewport) {
		window.visualViewport.addEventListener('resize', fitViewport);
		window.visualViewport.addEventListener('scroll', fitViewport);
	}

	var keyBarSetting = { key: 'keyBar', label: 'Key bar (touch screens)', type: 'boolean', default: true,
		apply: function (value) { keyBarOn = value; showKeyBar(); } };

	// (the page still works, in its own colours, if the look's files are not there)
	(typeof ParleyLook === 'undefined' ? { init: function () { return Promise.resolve(); }, button: function () { return document.createTextNode(''); } } : ParleyLook).init({
		// the terminal has its own Font setting (a fixed grid needs fixed-width fonts), so the look's Fixed-width font is left out
		fixedFont: false,
		settings: [
			{ key: 'fontSize', label: 'Terminal font size', type: 'number', min: 8, max: 32, step: 1, default: 14,
				apply: function (value) { fontSize = value; lookChanged(); } },
			{ key: 'fontFamily', label: 'Terminal font', type: 'choice', default: 'default',
				options: [{ value: 'default', label: 'System monospace' }, { value: 'menlo', label: 'Menlo' }, { value: 'consolas', label: 'Consolas' },
					{ value: 'dejavu', label: 'DejaVu Sans Mono' }, { value: 'courier', label: 'Courier New' }, { value: 'lucida', label: 'Lucida Console' }],
				apply: function (value) { fontFamily = FONTS[value] || FONTS['default']; lookChanged(); } },
			timeoutSetting,
			keyBarSetting
		],
		onTheme: function (theme) { lookTheme = theme; lookChanged(); }
	}).then(function () {
		if (typeof ParleyLook !== 'undefined') {
			$('look').appendChild(ParleyLook.button());
			$('loginLook').appendChild(ParleyLook.button());
		}
	});

	function api(path, options) {
		options = options || {};
		options.headers = Object.assign({ 'X-Fsh-Web': '1' }, options.headers || {});
		options.credentials = 'same-origin';
		return fetch(base + 'api/' + path, options);
	}

	function show(session) {
		var loggedIn = session && session.loggedIn;
		$('login').hidden = loggedIn;
		$('shell').hidden = !loggedIn;
		if (loggedIn) {
			limitTimeouts(session);
			csrf = session.csrf;
			$('who').textContent = session.user;
			openShell();
		} else {
			csrf = null;
			stopKeepAlive();
			$('name').focus();
		}
	}

	function openShell() {
		if (!term) {
			term = new Terminal({ cursorBlink: true, fontSize: fontSize, theme: termTheme(), minimumContrastRatio: 4, convertEol: false, scrollback: 5000 });
			fit = new FitAddon.FitAddon();
			term.loadAddon(fit);
			term.open($('terminal'));
			term.onData(function (data) { sendText(withModifiers(data)); });
			window.addEventListener('resize', sendSize);
		}
		term.reset();
		fit.fit();
		var scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
		ws = new WebSocket(scheme + '//' + location.host + base + 'ws/shell?csrf=' + encodeURIComponent(csrf));
		ws.binaryType = 'arraybuffer';
		$('state').textContent = 'connecting';
		ws.onopen = function () { $('state').textContent = ''; sendSize(); sendTimeout(); keepAlive(); term.focus(); };
		// The terminal draws more slowly than a command can write (ls -lR / froze the page): when
		// what it was given and has not drawn yet is large, the server is asked to wait.
		var behind = 0, paused = false, HIGH = 512 * 1024, LOW = 128 * 1024;
		function flow(pause) {
			if (ws && ws.readyState === WebSocket.OPEN && paused !== pause) {
				paused = pause;
				ws.send(JSON.stringify({ flow: pause ? 'pause' : 'resume' }));
			}
		}
		ws.onmessage = function (e) {
			if (e.data instanceof ArrayBuffer) {
				var n = e.data.byteLength;
				behind += n;
				if (behind > HIGH) { flow(true); }
				term.write(new Uint8Array(e.data), function () {
					behind -= n;
					if (behind < LOW) { flow(false); }
				});
			}
		};
		var mine = ws;
		ws.onclose = function (e) {
			if (ws !== mine) { return; }
			$('state').textContent = 'disconnected';
			ws = null;
			// the shell ended (the user typed exit): that is a logout
			if (e && e.code === 1000 && e.reason === 'the shell ended') { logout(); }
		};
	}

	function sendSize() {
		if (!term || !ws || ws.readyState !== WebSocket.OPEN) { return; }
		fit.fit();
		ws.send(JSON.stringify({ resize: { cols: term.cols, rows: term.rows } }));
	}

	$('login').addEventListener('submit', function (e) {
		e.preventDefault();
		$('error').textContent = '';
		var body = new URLSearchParams({ name: $('name').value, password: $('password').value });
		api('login', { method: 'POST', body: body }).then(function (r) {
			$('password').value = '';
			return r.json().then(function (j) {
				if (r.ok) { try { sessionStorage.setItem('fshTab', '1'); } catch (x) { } show(j); } else { $('error').textContent = j.error || 'login failed'; }
			});
		}).catch(function () { $('error').textContent = 'the server can\'t be reached'; });
	});

	function logout() {
		var open = ws;
		ws = null;
		if (open) { open.close(); }
		try { sessionStorage.removeItem('fshTab'); } catch (x) { }
		return api('logout', { method: 'POST', headers: { 'X-Fsh-Csrf': csrf || '' } }).then(function () { show({ loggedIn: false }); });
	}

	buildKeyBar();
	showKeyBar();

	$('logout').addEventListener('click', logout);

	// A session left from an earlier visit (the tab was closed, not logged out) is ended:
	// the page starts at the login form. A reload of this tab keeps its session.
	function resume(session) {
		var mine = false;
		try { mine = sessionStorage.getItem('fshTab') === '1'; } catch (x) { }
		if (session && session.loggedIn && !mine) {
			csrf = session.csrf;
			return logout();
		}
		show(session);
	}

	api('session').then(function (r) { return r.json(); }).then(resume).catch(function () { show({ loggedIn: false }); });
}());
