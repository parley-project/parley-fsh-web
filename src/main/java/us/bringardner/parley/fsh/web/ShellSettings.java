package us.bringardner.parley.fsh.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import us.bringardner.fsh.HostedSettings;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.tree.ConfinedFileSourceFactory;
import us.bringardner.parley.mail.store.FtpArea;

/**
 * What a user's shell is made of: a folder of the user's own that is the shell's / (it is kept between
 * logins, has a size limit, and nothing leads out of it), and the server folders the user may reach, connected
 * under /. Without a permission for a server folder, the shell has none.
 */
final class ShellSettings {

	static final String HOME_PARAM = "parley.fsh.web.home";
	static final String QUOTA_PARAM = "parley.fsh.web.quotaMB";
	static final String PATHS_PARAM = "parley.fsh.web.serverPaths";
	static final long DEFAULT_QUOTA_MB = 100;

	private final FileSource home;
	private final long quotaBytes;
	private final FtpArea store;

	/** @param home the folder the user folders are made in; quotaBytes: the most a user folder may hold, 0 for no limit */
	ShellSettings(FileSource home, long quotaBytes) {
		this(home, quotaBytes, null);
	}

	/**
	 * @param store when not null, the files are the mail store's: / is the user's folder of the FTP area, ~ is the user's own folder in it (no size limit), and home isn't used
	 */
	ShellSettings(FileSource home, long quotaBytes, FtpArea store) {
		this.home = home;
		this.quotaBytes = Math.max(0, quotaBytes);
		this.store = store;
	}

	/** true when the shell's files are the mail store's */
	boolean storeBacked() {
		return store != null;
	}

	/** the folder name for a user: letters, digits, _ and -, and everything else as %XX (so no user can be a path) */
	static String folderName(String user) {
		if( user == null || user.isEmpty() ) {
			throw new IllegalArgumentException("A user folder needs a user name");
		}
		StringBuilder sb = new StringBuilder();
		for(byte b : user.getBytes(StandardCharsets.UTF_8)) {
			char c = (char) (b & 0xff);
			if( c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-' ) {
				sb.append(c);
			} else {
				sb.append('%').append(String.format("%02X", b & 0xff));
			}
		}
		return sb.toString();
	}

	FileSource folderOf(String user) throws IOException {
		return home.getChild(folderName(user));
	}

	/** the folder the user's shell has as /, made if it is not there */
	FileSource userFolder(String user) throws IOException {
		FileSource dir = folderOf(user);
		if( !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory() ) {
			throw new IOException("Can't make the folder of " + user);
		}
		return dir;
	}

	/** the settings of this user's shell */
	HostedSettings settings(String user, ServerAccess access) throws IOException {
		HostedSettings.Builder b = HostedSettings.builder()
				.env("USER", user)
				.env("LOGNAME", user)
				.env("TERM", "xterm-256color");
		if( store != null ) {
			if( access.userRoot == null ) {
				throw new IOException(user + " has no " + FtpArea.USER_ROOT + ": the shell has no files for the user");
			}
			// / is the FTP area at the user's root (a limit, as the FTP server's), no size limit of its own; ~ is /DOMAIN/NAME in it
			FileSource area = store.filesOf(access.userRoot);
			String below = FtpArea.homeBelow(access.userRoot, store.homePath(user));
			FileSource mine = below == null ? area : FtpArea.child(area, below);
			if( mine == null ) {
				throw new IOException("The home of " + user + " is not a folder of the FTP area");
			}
			// (the home is made here, once; the shell itself only ever sees it through its confined /)
			if( !mine.isDirectory() && !mine.mkdirs() && !mine.isDirectory() ) {
				throw new IOException("Can't make the home of " + user);
			}
			b.root(new ConfinedFileSourceFactory(area, 0, false, "files").root())
					.env("HOME", below == null ? "/" : below);
		} else {
			b.root(new ConfinedFileSourceFactory(userFolder(user), quotaBytes, false, "home").root())
					// (the servers this user trusts are in their own folder, as /.ssh/known_hosts: see trust-host)
					.env("HOME", "/");
		}
		Set<String> used = new HashSet<>();
		if( access.all ) {
			used.add("server");
			b.mount("server", FileSource.of("/"));
		}
		for(ServerAccess.Folder f : access.folders) {
			FileSource dir = FileSource.of(f.path);
			if( !dir.isDirectory() ) {
				continue;
			}
			String name = unique(used, "server-" + plain(dir.getName()));
			b.mount(name, new ConfinedFileSourceFactory(dir, 0, f.readOnly, name).root());
		}
		return b.build();
	}

	private static String plain(String name) {
		String ret = name.replaceAll("[^A-Za-z0-9_.-]", "_");
		return ret.isEmpty() ? "folder" : ret;
	}

	private static String unique(Set<String> used, String name) {
		String ret = name;
		for(int i = 2; !used.add(ret); i++) {
			ret = name + "-" + i;
		}
		return ret;
	}
}
