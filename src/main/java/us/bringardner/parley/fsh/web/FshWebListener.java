package us.bringardner.parley.fsh.web;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;

import us.bringardner.fsh.Console;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.iam.registry.BasicUserRegistry;
import us.bringardner.parley.net.server.FileUserRegistry;

/**
 * Starts the application: the users, the open shells and the WebSocket endpoint.
 * <p>
 * A test or another application can put its own {@link UserRegistry} in the servlet context
 * under {@link #REGISTRY} before this runs (a listener of its own, or an embedded server).
 *
 * @author Tony Bringardner
 */
public class FshWebListener implements ServletContextListener, HttpSessionListener {

	/** servlet context attribute: the {@link UserRegistry} that logs users in */
	public static final String REGISTRY = "parley.fsh.web.registry";
	static final String SHELLS = "parley.fsh.web.shells";
	static final String ORIGINS = "parley.fsh.web.allowedOrigins";
	static final String USERS_PARAM = "parley.fsh.web.users";
	static final String SETTINGS = "parley.fsh.web.shellSettings";
	static final String SERVER_PATHS = "parley.fsh.web.serverPaths";
	static final String LOGIN_PERMISSION_PARAM = "parley.fsh.web.loginPermission";
	static final String LOGIN_PERMISSION = "parley.fsh.web.loginPermissionName";
	static final String ENDPOINT_PATH = "/ws/shell";

	private volatile WebShells shells;

	@Override
	public void contextInitialized(ServletContextEvent event) {
		ServletContext ctx = event.getServletContext();
		// the server's OS signals stay the server's, and "exit" ends a shell, never the JVM
		if( System.getProperty(Console.PROP_OS_SIGNALS) == null ) {
			System.setProperty(Console.PROP_OS_SIGNALS, "false");
		}
		Console.exitJvm = false;
		ctx.getSessionCookieConfig().setHttpOnly(true);
		ctx.getSessionCookieConfig().setAttribute("SameSite", "Strict");

		MailStore mail = mailStore(ctx);
		if( ctx.getAttribute(REGISTRY) == null ) {
			ctx.setAttribute(REGISTRY, loadRegistry(ctx, mail));
		}
		String permission = ctx.getInitParameter(LOGIN_PERMISSION_PARAM);
		if( permission == null || permission.trim().isEmpty() ) {
			permission = mail == null ? null : mail.loginPermission();
		}
		ctx.setAttribute(LOGIN_PERMISSION, permission == null || permission.trim().isEmpty() ? null : permission.trim());
		List<String> origins = new ArrayList<>();
		String extra = ctx.getInitParameter("parley.fsh.web.origins");
		if( extra != null ) {
			for(String o : extra.split(",")) {
				if( !o.trim().isEmpty() ) {
					origins.add(o.trim());
				}
			}
		}
		ctx.setAttribute(ORIGINS, origins);
		MailStore store = mail;
		ctx.setAttribute(SETTINGS, new ShellSettings(store == null ? homeFolder(ctx) : null, longParam(ctx, ShellSettings.QUOTA_PARAM, ShellSettings.DEFAULT_QUOTA_MB)*1024*1024, store));
		List<String> offered = new ArrayList<>();
		String paths = ctx.getInitParameter(ShellSettings.PATHS_PARAM);
		if( paths != null ) {
			for(String p : paths.split(",")) {
				if( !p.trim().isEmpty() ) {
					offered.add(p.trim());
				}
			}
		}
		ctx.setAttribute(SERVER_PATHS, offered);
		shells = new WebShells(intParam(ctx, "parley.fsh.web.maxShells", 20), intParam(ctx, "parley.fsh.web.idleMinutes", 30),
				intParam(ctx, "parley.fsh.web.maxIdleMinutes", WebShells.DEFAULT_MAX_IDLE_MINUTES));
		ctx.setAttribute(SHELLS, shells);

		ServerContainer container = (ServerContainer) ctx.getAttribute("jakarta.websocket.server.ServerContainer");
		if( container == null ) {
			ctx.log("fsh-web: the container has no WebSocket support: no shells can be opened");
			return;
		}
		try {
			container.addEndpoint(ServerEndpointConfig.Builder.create(ShellEndpoint.class, ENDPOINT_PATH)
					.configurator(new ShellEndpoint.Configurator(ctx)).build());
		} catch (DeploymentException e) {
			throw new IllegalStateException("Can't add the shell endpoint: " + e.getMessage(), e);
		}
	}

	/**
	 * The mail suite's store when the application is given the suite's settings files (context parameter
	 * parley.fsh.web.mailSettings, comma separated, a later file wins); null for a shell with a folder of its own.
	 * A store that is named and can't be read stops the application: a shell never starts with another layout.
	 */
	private static MailStore mailStore(ServletContext ctx) {
		String names = ctx.getInitParameter(MailStore.SETTINGS_PARAM);
		if( names == null || names.trim().isEmpty() ) {
			names = System.getProperty(MailStore.SETTINGS_PARAM);
		}
		if( names == null || names.trim().isEmpty() ) {
			return null;
		}
		try {
			List<FileSource> files = new ArrayList<>();
			for(String n : names.split(",")) {
				if( !n.trim().isEmpty() ) {
					files.add(FileSource.of(n.trim()));
				}
			}
			return MailStore.read(files);
		} catch (IOException | RuntimeException e) {
			ctx.log("fsh-web: can't read the mail settings " + names + ": " + e.getMessage());
			throw new IllegalStateException("fsh-web: can't read the mail settings " + names + ": " + e.getMessage(), e);
		}
	}

	private static FileSource homeFolder(ServletContext ctx) {
		String path = ctx.getInitParameter(ShellSettings.HOME_PARAM);
		if( path == null || path.trim().isEmpty() ) {
			path = System.getProperty(ShellSettings.HOME_PARAM);
		}
		if( path == null || path.trim().isEmpty() ) {
			path = System.getProperty("user.home") + "/.parley/fsh-web/home";
		}
		try {
			return FileSource.of(path.trim());
		} catch (IOException e) {
			throw new IllegalStateException("fsh-web: can't use the home folder " + path + ": " + e.getMessage(), e);
		}
	}

	private static long longParam(ServletContext ctx, String name, long dflt) {
		try {
			return Long.parseLong(ctx.getInitParameter(name).trim());
		} catch (RuntimeException e) {
			return dflt;
		}
	}

	private static int intParam(ServletContext ctx, String name, int dflt) {
		try {
			return Integer.parseInt(ctx.getInitParameter(name).trim());
		} catch (RuntimeException e) {
			return dflt;
		}
	}

	private UserRegistry loadRegistry(ServletContext ctx, MailStore mail) {
		String path = ctx.getInitParameter(USERS_PARAM);
		if( path == null || path.trim().isEmpty() ) {
			path = System.getProperty(USERS_PARAM);
		}
		if( (path == null || path.trim().isEmpty()) && mail != null && mail.usersFile() != null ) {
			path = mail.usersFile(); // the suite's users: one list of users for the mail suite and the shell
		}
		if( path == null || path.trim().isEmpty() ) {
			path = System.getProperty("user.home") + "/.parley/fsh-web/users.txt";
		}
		try {
			FileUserRegistry registry = new FileUserRegistry();
			registry.initialize(MailStore.fileOf(path));
			return registry;
		} catch (IOException | RuntimeException e) {
			// nobody can log in until the file is there and the application is started again
			ctx.log("fsh-web: can't read the users file " + path + ": " + e.getMessage());
			return new BasicUserRegistry();
		}
	}

	@Override
	public void contextDestroyed(ServletContextEvent event) {
		WebShells s = shells;
		if( s != null ) {
			s.shutdown();
		}
	}

	@Override
	public void sessionDestroyed(HttpSessionEvent se) {
		WebShells s = shells;
		if( s != null ) {
			s.closeSession(se.getSession().getId());
		}
	}
}
