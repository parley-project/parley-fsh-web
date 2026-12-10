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
 * follows from the same files: the user registry ({@code parley.iam.registry}), the FTP server's folder in the
 * store ({@code parley.mail.ftp.root}, default {@value #DEFAULT_FTP_FOLDER}) and the permission a user needs to
 * log in ({@code parley.mail.ftp.loginPermission}).
 * <p>
 * A user's files are the FTP area at the user's {@code userRoot} (the registry's attribute the admin keeps): a limit
 * on what the user reaches. The user's home ({@code ~/}) is the user's own folder in it, {@code /DOMAIN/NAME}. The
 * store is opened when it is first needed and again when that failed.
 */
final class MailStore {

	static final String SETTINGS_PARAM = "parley.fsh.web.mailSettings";
	static final String DEFAULT_SETTINGS = "/etc/parley/parley-mail.properties";
	static final String DATA_STORE = "parley.mail.dataStore";
	static final String ROOT = "parley.mail.root";
	static final String REGISTRY = "parley.iam.registry";
	static final String REGISTRY_FILE = "parley.iam.registry.file";
	static final String FTP_ROOT = "parley.mail.ftp.root";
	static final String FTP_PRIMARY_ROOT = "parley.mail.ftp.primaryRoot";
	static final String FTP_DOMAIN_ROOT = "parley.mail.ftp.domainRoot";
	static final String FTP_LOGIN_PERMISSION = "parley.mail.ftp.loginPermission";
	static final String DEFAULT_FTP_FOLDER = ".ftp";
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

	/** the class of the suite's user registry, as the suite names it, or null */
	String registryClass() {
		return get(REGISTRY);
	}

	/** the suite's users file ({@code parley.iam.registry.file}), or null */
	String registryFile() {
		return get(REGISTRY_FILE);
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

	/**
	 * Where the user's home is in the FTP area, as a path below the FTP server's root: the user's domain folder (the
	 * suite's {@code primaryRoot} and {@code domainRoot} settings, as the FTP server makes it) and the user's name
	 * in it: {@code /bringardner.us/tony} for tony@bringardner.us.
	 */
	String homePath(String user) {
		int at = user.lastIndexOf('@');
		String name = at < 0 ? user : user.substring(0, at);
		String domain = at < 0 || at == user.length() - 1 ? "" : user.substring(at + 1);
		if( name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0 ) {
			name = ShellSettings.folderName(user);
		}
		String folder = domain.isEmpty() ? "" : domainFolder(get(FTP_PRIMARY_ROOT), get(FTP_DOMAIN_ROOT), domain);
		return (folder.equals("/") ? "" : folder) + "/" + name;
	}

	/** the user's home as the user's shell sees it: HOME is HOME_PATH below the user's root; null when it is not inside it */
	static String homeBelow(String userRoot, String homePath) {
		String root = normalized(userRoot);
		String home = normalized(homePath);
		if( root.equals("/") ) {
			return home;
		}
		return home.equals(root) ? "/" : home.startsWith(root + "/") ? home.substring(root.length()) : null;
	}

	private static String normalized(String path) {
		StringBuilder sb = new StringBuilder();
		for(String seg : path.trim().replace('\\', '/').split("/")) {
			if( !seg.isEmpty() ) {
				sb.append('/').append(seg);
			}
		}
		return sb.length() == 0 ? "/" : sb.toString();
	}

	/** the folder of a domain below the FTP server's root, from primaryRoot and domainRoot (as the suite's admin gives each user's root) */
	static String domainFolder(String primaryRoot, String domainRoot, String domain) {
		String name = domain.toLowerCase(java.util.Locale.ROOT);
		String p = absolute(primaryRoot);
		String d = absolute(domainRoot);
		if( p == null || d == null || d.contains("{name}") ) {
			return "/" + name;
		}
		String path = d.replace("{domain}", name);
		String[] a = p.split("/");
		String[] b = d.split("/");
		StringBuilder base = new StringBuilder();
		for(int i = 1; i < a.length && i < b.length; i++) {
			if( b[i].contains("{") || !a[i].equals(b[i]) ) {
				break;
			}
			base.append('/').append(a[i]);
		}
		String rel = base.length() == 0 ? path : path.substring(base.length());
		return rel.isEmpty() ? "/" : rel;
	}

	private static String absolute(String value) {
		if( value == null || value.trim().isEmpty() ) {
			return null;
		}
		String v = value.trim().replace('\\', '/');
		while( v.length() > 1 && v.endsWith("/") ) {
			v = v.substring(0, v.length() - 1);
		}
		return v.startsWith("/") && usableRoot(v) ? v : null;
	}

	/** the user's home: a folder in the FTP area, made when it is missing (null when the path is not a folder of the area) */
	FileSource homeOf(String user) throws IOException {
		FileSource dir = child(ftpFolder(), homePath(user));
		return dir == null ? null : made(dir);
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
