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

	// (the page still works, in its own colours, if the look's files are not there)
	(typeof ParleyLook === 'undefined' ? { init: function () { return Promise.resolve(); }, button: function () { return document.createTextNode(''); } } : ParleyLook).init({
		settings: [
			{ key: 'fontSize', label: 'Font size', type: 'number', min: 8, max: 32, step: 1, default: 14,
				apply: function (value) { fontSize = value; lookChanged(); } },
			{ key: 'fontFamily', label: 'Font', type: 'choice', default: 'default',
				options: [{ value: 'default', label: 'System monospace' }, { value: 'menlo', label: 'Menlo' }, { value: 'consolas', label: 'Consolas' },
					{ value: 'dejavu', label: 'DejaVu Sans Mono' }, { value: 'courier', label: 'Courier New' }, { value: 'lucida', label: 'Lucida Console' }],
				apply: function (value) { fontFamily = FONTS[value] || FONTS['default']; lookChanged(); } },
			timeoutSetting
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
			term.onData(function (data) {
				lastKey = Date.now();
				if (ws && ws.readyState === WebSocket.OPEN) {
					ws.send(new TextEncoder().encode(data));
				}
			});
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
