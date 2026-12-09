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
