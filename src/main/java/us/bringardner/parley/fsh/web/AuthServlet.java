package us.bringardner.parley.fsh.web;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import us.bringardner.parley.iam.AuthenticationResult;
import us.bringardner.parley.iam.AuthorizationResult;
import us.bringardner.parley.iam.Requester;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.iam.credential.PasswordCredential;
import us.bringardner.parley.iam.permission.BasicParleyPermission;
import us.bringardner.parley.mail.store.FtpArea;

/**
 * Login, logout and who is logged in:
 * <ul>
 * <li>GET /api/session: {"loggedIn":false} or {"loggedIn":true,"user":"..","csrf":"..","idleMinutes":30,"maxIdleMinutes":480}</li>
 * <li>POST /api/login (form fields name and password, header X-Fsh-Web): logs in with the
 * user registry; the user needs the {@code shell} permission</li>
 * <li>POST /api/logout (header X-Fsh-Csrf): ends the login and its shells</li>
 * </ul>
 *
 * @author Tony Bringardner
 */
public class AuthServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;

	static final String USER = "fsh.user";
	static final String CSRF = "fsh.csrf";
	static final String ACCESS = "fsh.access";
	static final String ADDRESS = "fsh.address";
	static final String SERVER_NAME = "parley-fsh-web";
	static final String SHELL_PERMISSION = "shell";

	private static final int MAX_FAILURES = 5;
	private static final long LOCK_MS = 60_000;
	private static final long FAILURE_DELAY_MS = 400;

	private static final SecureRandom RANDOM = new SecureRandom();

	private static final class Failures {
		int count;
		long until;
	}

	private final transient ConcurrentHashMap<String, Failures> failures = new ConcurrentHashMap<>();

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if( !"/session".equals(req.getPathInfo()) ) {
			resp.sendError(404);
			return;
		}
		HttpSession session = req.getSession(false);
		Object user = session == null ? null : session.getAttribute(USER);
		if( user == null ) {
			json(resp, 200, "{\"loggedIn\":false}");
		} else {
			json(resp, 200, loggedIn(user.toString(), (String) session.getAttribute(CSRF)));
		}
	}

	@Override
	protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String path = req.getPathInfo();
		if( "/login".equals(path) ) {
			login(req, resp);
		} else if( "/logout".equals(path) ) {
			logout(req, resp);
		} else {
			resp.sendError(404);
		}
	}

	private void login(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		// a custom header can't be sent by a form on another site
		if( req.getHeader("X-Fsh-Web") == null || !sameOrigin(req) ) {
			json(resp, 403, "{\"error\":\"not allowed\"}");
			return;
		}
		String key = req.getRemoteAddr();
		Failures f = failures.computeIfAbsent(key, k -> new Failures());
		synchronized (f) {
			if( f.until > System.currentTimeMillis() ) {
				json(resp, 429, "{\"error\":\"too many failed logins: try again in a minute\"}");
				return;
			}
		}
		String name = req.getParameter("name");
		String password = req.getParameter("password");
		UserRegistry registry = (UserRegistry) getServletContext().getAttribute(FshWebListener.REGISTRY);
		String problem = null;
		AuthenticationResult result = null;
		String userRoot = null;
		if( name == null || name.isEmpty() || password == null || registry == null ) {
			problem = "a name and a password are needed";
		} else {
			char[] pw = password.toCharArray();
			Requester requester = requester(req);
			PasswordCredential credential = new PasswordCredential(name, pw, requester);
			try {
				result = registry.authenticate(credential);
			} finally {
				credential.clear();
			}
			switch (result.getStatus()) {
			case AUTHENTICATED:
				AuthorizationResult shell = registry.checkPermission(requester.loggedIn(result),
						new BasicParleyPermission(SHELL_PERMISSION, null), null);
				if( shell.getStatus() == AuthorizationResult.Status.UNAVAILABLE ) {
					json(resp, 503, "{\"error\":\"logins are not available now\"}");
					return;
				}
				String loginPermission = (String) getServletContext().getAttribute(FshWebListener.LOGIN_PERMISSION);
				if( loginPermission != null ) {
					// the suite's rule for logins (the FTP server's loginPermission): it is the permission to use the shell
					AuthorizationResult admitted = registry.checkPermission(requester.loggedIn(result),
							new BasicParleyPermission(loginPermission, null), null);
					if( admitted.getStatus() == AuthorizationResult.Status.UNAVAILABLE ) {
						json(resp, 503, "{\"error\":\"logins are not available now\"}");
						return;
					}
					if( admitted.getStatus() != AuthorizationResult.Status.ALLOWED ) {
						problem = "refused";
					}
				} else if( shell.getStatus() != AuthorizationResult.Status.ALLOWED ) {
					problem = "refused";
				}
				if( problem == null && ((ShellSettings) getServletContext().getAttribute(FshWebListener.SETTINGS)).storeBacked() ) {
					// the user's files are the FTP area at the user's root, as the FTP server gives it: a user without one has no files
					Object root = result.getPrincipal().getAttribute(FtpArea.USER_ROOT);
					if( root == null || root.toString().trim().isEmpty() || !FtpArea.usableRoot(root.toString()) ) {
						getServletContext().log("fsh-web: " + result.getPrincipal().getName() + " has no usable " + FtpArea.USER_ROOT + ": login refused");
						problem = "refused";
					} else {
						userRoot = root.toString();
					}
				}
				break;
			case UNAVAILABLE:
				json(resp, 503, "{\"error\":\"logins are not available now\"}");
				return;
			default:
				problem = "refused";
			}
		}
		if( problem != null ) {
			synchronized (f) {
				if( ++f.count >= MAX_FAILURES ) {
					f.count = 0;
					f.until = System.currentTimeMillis() + LOCK_MS;
				}
			}
			try {
				Thread.sleep(FAILURE_DELAY_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			// the same answer for an unknown user, a wrong password and a user who may not use a shell
			json(resp, 401, "{\"error\":\"login refused\"}");
			return;
		}
		failures.remove(key);
		// a new session id at login (no session fixation)
		HttpSession old = req.getSession(false);
		if( old != null ) {
			old.invalidate();
		}
		HttpSession session = req.getSession(true);
		String user = result.getPrincipal().getName();
		String csrf = newToken();
		session.setAttribute(USER, user);
		session.setAttribute(CSRF, csrf);
		session.setAttribute(ADDRESS, req.getRemoteAddr());
		@SuppressWarnings("unchecked")
		java.util.List<String> offered = (java.util.List<String>) getServletContext().getAttribute(FshWebListener.SERVER_PATHS);
		boolean store = ((ShellSettings) getServletContext().getAttribute(FshWebListener.SETTINGS)).storeBacked();
		java.util.List<String> paths = offered == null ? java.util.List.of() : offered;
		// (the suite's admin covers every permission: its disk access is only for who was granted it by name)
		ServerAccess access = store ? ServerAccess.ofGranted(registry, result.getPrincipal(), paths)
				: ServerAccess.of(registry, requester(req).loggedIn(result), paths);
		if( store ) {
			access = access.withUserRoot(userRoot);
		}
		session.setAttribute(ACCESS, access);
		json(resp, 200, loggedIn(user, csrf));
	}

	/** (the page offers the user's choices of idle time up to the server's most) */
	private String loggedIn(String user, String csrf) {
		WebShells shells = (WebShells) getServletContext().getAttribute(FshWebListener.SHELLS);
		String idle = shells == null ? "" : ",\"idleMinutes\":" + shells.idleMinutes() + ",\"maxIdleMinutes\":" + shells.maxIdleMinutes();
		return "{\"loggedIn\":true,\"user\":" + quote(user) + ",\"csrf\":" + quote(csrf) + idle + "}";
	}

	private void logout(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		HttpSession session = req.getSession(false);
		if( session != null && session.getAttribute(USER) != null ) {
			if( !csrfOk(session, req.getHeader("X-Fsh-Csrf")) ) {
				json(resp, 403, "{\"error\":\"not allowed\"}");
				return;
			}
			session.invalidate();
		}
		json(resp, 200, "{\"loggedIn\":false}");
	}

	private static Requester requester(HttpServletRequest req) {
		InetAddress address = null;
		try {
			address = InetAddress.getByName(req.getRemoteAddr());
		} catch (UnknownHostException e) {
			// no address
		}
		return Requester.connected(address, req.getLocalPort(), req.isSecure(), Requester.Transport.TCP, SERVER_NAME);
	}

	/**
	 * An Origin header, when the browser sends one, names this site. The name and port come from the
	 * container's view of the request (with HTTP/2 there is no Host header, only the :authority the
	 * container turns into the server name), with the Host header as a second chance behind a proxy.
	 */
	static boolean sameOrigin(HttpServletRequest req) {
		String origin = req.getHeader("Origin");
		if( origin == null ) {
			return true;
		}
		String base = req.getScheme() + "://" + req.getServerName();
		int port = req.getServerPort();
		boolean standard = (req.isSecure() && port == 443) || (!req.isSecure() && port == 80);
		if( origin.equals(standard || port <= 0 ? base : base + ":" + port) ) {
			return true;
		}
		String host = req.getHeader("Host");
		return host != null && (origin.equals("http://" + host) || origin.equals("https://" + host));
	}

	static boolean csrfOk(HttpSession session, String given) {
		Object expected = session == null ? null : session.getAttribute(CSRF);
		return expected != null && given != null
				&& MessageDigest.isEqual(expected.toString().getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
	}

	private static String newToken() {
		byte[] b = new byte[32];
		RANDOM.nextBytes(b);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
	}

	private static void json(HttpServletResponse resp, int status, String body) throws IOException {
		resp.setStatus(status);
		resp.setContentType("application/json");
		resp.setCharacterEncoding("UTF-8");
		resp.setHeader("Cache-Control", "no-store");
		resp.getWriter().write(body);
	}

	static String quote(String s) {
		StringBuilder sb = new StringBuilder("\"");
		for(int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if( c == '"' || c == '\\' ) {
				sb.append('\\').append(c);
			} else if( c < 0x20 ) {
				sb.append(String.format("\\u%04x", (int) c));
			} else {
				sb.append(c);
			}
		}
		return sb.append('"').toString();
	}
}
