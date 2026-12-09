package us.bringardner.parley.fsh.web;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;

/**
 * The mail suite's store, as the shell uses it: the shell finds it the way the suite's servers and its admin
 * do, from the suite's settings files ({@code parley.mail.dataStore}, a path or a {@code filesource:} URL, and
 * {@code parley.mail.root}, a path inside it or a URL of its own), and takes the suite's other settings it
 * follows from the same files: the users file ({@code parley.mail.users}), the FTP server's folder in the
 * store ({@code parley.mail.ftp.root}, default {@value #DEFAULT_FTP_FOLDER}) and the permission a user needs to
 * log in ({@code parley.mail.ftp.loginPermission}).
 * <p>
 * A user's files are the FTP area at the user's {@code userRoot} (the registry's attribute the admin keeps);
 * the user's private area (the shell's {@code ~/}) is {@value #PRIVATE_FOLDER}/NAME in the store, outside the
 * FTP area. The store is opened when it is first needed and again when that failed.
 */
final class MailStore {

	static final String SETTINGS_PARAM = "parley.fsh.web.mailSettings";
	static final String DEFAULT_SETTINGS = "/etc/parley/parley-mail.properties";
	static final String DATA_STORE = "parley.mail.dataStore";
	static final String ROOT = "parley.mail.root";
	static final String USERS = "parley.mail.users";
	static final String FTP_ROOT = "parley.mail.ftp.root";
	static final String FTP_LOGIN_PERMISSION = "parley.mail.ftp.loginPermission";
	static final String DEFAULT_FTP_FOLDER = ".ftp";
	/** the folder of the shell's private areas, in the store and outside the FTP area (hidden: no maildrop) */
	static final String PRIVATE_FOLDER = ".fsh";
	/** the registry attribute that is the user's folder in the FTP area */
	static final String USER_ROOT = "userRoot";

	private final Properties settings;
	private FileSource root;

	private MailStore(Properties settings) {
		this.settings = settings;
	}

	/**
	 * @param files the suite's settings files in order (a later one wins); the first must be there, the others are
	 *              read when they are
	 */
	static MailStore read(List<FileSource> files) throws IOException {
		Properties p = new Properties();
		boolean first = true;
		for(FileSource f : files) {
			if( !f.isFile() ) {
				if( first ) {
					throw new IOException("The mail settings file " + f.getAbsolutePath() + " isn't there");
				}
				continue;
			}
			first = false;
			try (Reader r = new InputStreamReader(f.getInputStream(), StandardCharsets.UTF_8)) {
				p.load(r);
			}
		}
		MailStore ret = new MailStore(p);
		if( ret.get(DATA_STORE) == null && ret.get(ROOT) == null ) {
			throw new IOException("The mail settings name no store (set " + ROOT + " or " + DATA_STORE + ")");
		}
		return ret;
	}

	/** a setting as the suite's servers find it: the environment variable, then the system property, then the settings files */
	private String get(String key) {
		String v = us.bringardner.parley.core.BaseObject.environmentName(key) == null ? null
				: System.getenv(us.bringardner.parley.core.BaseObject.environmentName(key));
		if( v == null ) {
			v = System.getProperty(key);
		}
		if( v == null ) {
			v = settings.getProperty(key);
		}
		return v == null || v.trim().isEmpty() ? null : v.trim();
	}

	/** the suite's users file, as the suite names it, or null */
	String usersFile() {
		return get(USERS);
	}

	FileSource users() throws IOException {
		String u = usersFile();
		if( u == null ) {
			throw new IOException("The mail settings name no users file (" + USERS + ")");
		}
		return fileOf(u);
	}

	/** the permission a user needs to log in to the FTP server, or null for none */
	String loginPermission() {
		return get(FTP_LOGIN_PERMISSION);
	}

	private static boolean isUrl(String text) {
		return text.regionMatches(true, 0, "filesource:", 0, 11);
	}

	/** a file a setting names: a {@code filesource:} URL (given its handler here: Tomcat's class loader can't find it) or a path */
	static FileSource fileOf(String text) throws IOException {
		String v = text.trim();
		if( !isUrl(v) ) {
			return FileSource.of(v);
		}
		try {
			return FileSourceFactory.getFileSource(new URL(null, v, new us.bringardner.parley.files.filesource.Handler()));
		} catch (IOException | RuntimeException e) {
			// (a URL's query holds the connection's secrets: never in a message)
			String why = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
			IOException clean = new IOException(why.replace(v, FileSourceFactory.safe(v)));
			clean.setStackTrace(e.getStackTrace());
			throw clean;
		}
	}

	/** the mail root, opened as the suite's servers open it (and made if it isn't there) */
	synchronized FileSource root() throws IOException {
		if( root != null ) {
			return root;
		}
		String store = get(DATA_STORE);
		String path = get(ROOT);
		FileSource ret;
		if( path != null && (isUrl(path) || store == null) ) {
			ret = fileOf(path);
		} else {
			FileSource top = fileOf(store);
			String rel = path == null ? "" : path.startsWith("/") ? path.substring(1) : path;
			ret = rel.isEmpty() ? top : top.getChild(rel);
		}
		if( !ret.exists() && !ret.mkdirs() ) {
			throw new IOException("Can't make the mail root");
		}
		if( !ret.isDirectory() ) {
			throw new IOException("The mail root is not a folder");
		}
		root = ret;
		return ret;
	}

	/** the FTP server's own folder in the store */
	FileSource ftpFolder() throws IOException {
		String name = get(FTP_ROOT);
		if( name == null ) {
			name = DEFAULT_FTP_FOLDER;
		}
		FileSource r = root();
		FileSource ret = child(r, name);
		if( ret == null || ret.getAbsolutePath().equals(r.getAbsolutePath()) ) {
			throw new IOException(FTP_ROOT + " must be a folder under the mail root");
		}
		return made(ret);
	}

	/** the user's files: the FTP area at USER_ROOT (as the FTP server gives it to the user); never a folder outside the area */
	FileSource filesOf(String userRoot) throws IOException {
		FileSource area = ftpFolder();
		FileSource dir = child(area, userRoot);
		if( dir == null ) {
			throw new IOException("The folder " + userRoot + " is not a folder of the FTP area");
		}
		return made(dir);
	}

	/** the user's private area: in the store, outside the FTP area */
	FileSource privateOf(String user) throws IOException {
		return made(root().getChild(PRIVATE_FOLDER).getChild(ShellSettings.folderName(user)));
	}

	/** true when PATH names a folder below the FTP area (no ".." or "." and no NUL) */
	static boolean usableRoot(String path) {
		for(String seg : path.trim().replace('\\', '/').split("/")) {
			if( seg.equals(".") || seg.equals("..") || seg.indexOf('\0') >= 0 ) {
				return false;
			}
		}
		return true;
	}

	/** PATH below the folder, one name at a time; null when it has a name that leads out ("..", ".") or isn't a name */
	static FileSource child(FileSource folder, String path) throws IOException {
		if( !usableRoot(path) ) {
			return null;
		}
		FileSource dir = folder;
		for(String seg : path.trim().replace('\\', '/').split("/")) {
			if( seg.isEmpty() ) {
				continue;
			}
			if( seg.equals(".") || seg.equals("..") || seg.indexOf('\0') >= 0 ) {
				return null;
			}
			dir = dir.getChild(seg);
		}
		return dir;
	}

	private static FileSource made(FileSource dir) throws IOException {
		if( !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory() ) {
			throw new IOException("Can't make the folder " + dir.getAbsolutePath());
		}
		return dir;
	}
}
