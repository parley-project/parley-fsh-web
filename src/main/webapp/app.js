(function () {
	'use strict';
	var base = location.pathname.replace(/[^/]*$/, '');
	var csrf = null, ws = null, term = null, fit = null;
	var $ = function (id) { return document.getElementById(id); };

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
			csrf = session.csrf;
			$('who').textContent = session.user;
			openShell();
		} else {
			csrf = null;
			$('name').focus();
		}
	}

	function openShell() {
		if (!term) {
			term = new Terminal({ cursorBlink: true, fontSize: 14, convertEol: false, scrollback: 5000 });
			fit = new FitAddon.FitAddon();
			term.loadAddon(fit);
			term.open($('terminal'));
			term.onData(function (data) {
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
		ws.onopen = function () { $('state').textContent = ''; sendSize(); term.focus(); };
		ws.onmessage = function (e) {
			if (e.data instanceof ArrayBuffer) { term.write(new Uint8Array(e.data)); }
		};
		ws.onclose = function () { $('state').textContent = 'disconnected'; ws = null; };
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
				if (r.ok) { show(j); } else { $('error').textContent = j.error || 'login failed'; }
			});
		}).catch(function () { $('error').textContent = 'the server can\'t be reached'; });
	});

	$('logout').addEventListener('click', function () {
		if (ws) { ws.close(); }
		api('logout', { method: 'POST', headers: { 'X-Fsh-Csrf': csrf || '' } }).then(function () { show({ loggedIn: false }); });
	});

	api('session').then(function (r) { return r.json(); }).then(show).catch(function () { show({ loggedIn: false }); });
}());
