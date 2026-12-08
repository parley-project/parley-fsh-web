# parley-fsh-web

fsh, the Parley shell, in a browser. A war for Tomcat 10.1 or later: a login page, then a terminal
(xterm.js, bundled under `vendor/`) on a WebSocket to a **hosted** fsh console.

- The shell has **no local disk and no programs of the server**: it starts on an empty in-memory
  file system, its environment is empty, and `connect` can't reach the server's disk (see
  `HostedSettings` in parley-fsh). Users `connect` to other file systems (ftp, sftp, webdav ...).
- Users log in with parley-iam (`UserRegistry`); a user needs the `shell` permission.
- The users file is a `FileUserRegistry` file: the `parley.fsh.web.users` context parameter, the
  system property of that name, or `~/.parley/fsh-web/users.txt`.
- Logins: header `X-Fsh-Web` and a same-origin check, a lock after 5 failures from an address;
  the session cookie is HttpOnly and SameSite=Strict; the WebSocket needs the session, the page's
  origin and the session's CSRF token.
- `parley.fsh.web.maxShells` (20) and `parley.fsh.web.idleMinutes` (30) limit the shells.
- `edit` (Scribe and vi), `browse` and `view` run full screen in the page, on the session's own terminal.

Build: `mvn package` gives `target/parley-fsh-web.war`.
