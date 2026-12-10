# parley-fsh-web

fsh, the Parley shell, in a browser. A war for Tomcat 10.1 or later: a login page, then a terminal
(xterm.js, bundled under `vendor/`) on a WebSocket to a **hosted** fsh console.

- The shell has **no local disk and no programs of the server**: it starts on an empty in-memory
  file system, its environment is empty, and `connect` can't reach the server's disk (see
  `HostedSettings` in parley-fsh). Users `connect` to other file systems (ftp, sftp, webdav ...).
- Users log in with parley-iam (`UserRegistry`); a user needs the `shell` permission.
- The user registry is the class named by `parley.iam.registry` (the environment, a system property or the mail suite's
  settings files), made with its no-argument constructor and initialized with the prefix `parley.fsh.web`. For a users file
  (`FileUserRegistry`) the file is `parley.fsh.web.file` (the `parley.fsh.web.users` context parameter or system property gives
  it), else `parley.iam.registry.file`. With no registry named, or one that can't be made, the application doesn't start.
- Logins: header `X-Fsh-Web` and a same-origin check, a lock after 5 failures from an address;
  the session cookie is HttpOnly and SameSite=Strict; the WebSocket needs the session, the page's
  origin and the session's CSRF token.
- `parley.fsh.web.maxShells` (20) and `parley.fsh.web.idleMinutes` (30) limit the shells.
  `parley.fsh.web.maxIdleMinutes` (480) is the most idle time a user may choose for their own shells.
- The look is the Parley look of parley-mail-admin and parley-files-viewer, from parley-brand (`/parley-look/`): a Look & feel
  button opens a dialog with the themes (the terminal takes the theme's colours, with an ANSI set for dark or light
  backgrounds), the font size, the font family and the session timeout (15 minutes to 8 hours, within
  `maxIdleMinutes`); the browser remembers the choice, and the timeout is sent to the server when the shell connects or the
  choice changes. Typing keeps the shell and the login session alive.
- On a touch screen a key bar above the soft keyboard sends Esc, Tab, Ctrl and Alt (a tap arms the next key, a second tap
  locks it), the arrows (they repeat while held), Home, End, PgUp, PgDn and `| ~ / -`. A Look & feel setting turns it off;
  it never shows with a mouse.
- `edit` (Scribe and vi), `browse` and `view` run full screen in the page, on the session's own terminal.

Build: `mvn package` gives `target/parley-fsh-web.war`.

## Files and the server's disk

A shell's `/` is a folder of the user's own, `<home>/<user>/` (the user name is written with `%XX` for anything but
letters, digits, `_` and `-`, so no name is a path). It is kept between logins, has a size limit, and nothing in
it leads out: `..` stops at `/`, and a symbolic link that points outside is not there. Symbolic links can't be made.
The servers a user trusts for `connect sftp` are kept in it too (`/.ssh/known_hosts`); the user adds one with
`trust-host HOST`, which shows the key's fingerprint and asks. Saved connections (`connect -s`) are kept in it too (`/.parley/fsh/connections`). Two logins of a user have their
own shells and the same folder.

Context parameters:

| parameter | meaning | default |
|---|---|---|
| `parley.fsh.web.home` | where the user folders are made | `~/.parley/fsh-web/home` |
| `parley.fsh.web.quotaMB` | most a user folder may hold, in MB (0: no limit) | 100 |
| `parley.fsh.web.serverPaths` | server folders that can be offered, separated by commas | none |

The user registry decides who reaches the server's disk, with these permissions (a user needs `shell` as well):

- `shell.localdisk:/srv/data:rw` or `shell.localdisk:/srv/data:ro`: the folder is connected at `/server-data`,
  and the shell can't leave it. Only a folder on `serverPaths` can be reached, whatever the registry says.
- `shell.localdisk.all`: the whole server disk at `/server`, with the rights of the account Tomcat runs as. Give it
  to named accounts only, and run Tomcat as an account of its own, not root. Each such shell is logged (user, address,
  start and end).
