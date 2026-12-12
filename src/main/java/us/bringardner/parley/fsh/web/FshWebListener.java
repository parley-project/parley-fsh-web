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
import us.bringardner.parley.mail.store.FtpArea;

/**
 * Starts the application: the users, the open shells and the WebSocket endpoint.
 * <p>
 * A test or another application can put its own {@link UserRegistry} in the servlet context
 * under {@link #REGISTRY} before this runs (a listener of its own, or an embedded server).
 *
 * @author Tony Bringardner
 */
public class FshWebListener implements ServletContextListener, HttpSessionListener {

	/** context parameter (or system property): the mail suite's settings files, comma separated, a later file wins */
	static final String MAIL_SETTINGS_PARAM = "parley.fsh.web.mailSettings";

	/** servlet context attribute: the {@link UserRegistry} that logs users in */
	public static final String REGISTRY = "parley.fsh.web.registry";
	static final String SHELLS = "parley.fsh.web.shells";
	static final String ORIGINS = "parley.fsh.web.allowedOrigins";
	static final String USERS_PARAM = "parley.fsh.web.users";
	/** the prefix of this application's settings, the one its user registry is initialized with */
	static final String PREFIX = "parley.fsh.web";
	static final String PROPERTY_FILE = "file";
	static final String SETTINGS = "parley.fsh.web.shellSettings";
	static final String SERVER_PATHS = "parley.fsh.web.serverPaths";
	static final String LOGIN_PERMISSION_PARAM = "parley.fsh.web.loginPermission";
	static final String LOGIN_PERMISSION = "parley.fsh.web.loginPermissionName";
	static final String ENDPOINT_PATH = "/ws/shell";

	private volatile WebShells shells;
	/** the system properties this listener set for the registry's sake, cleared when the application stops */
	private final List<String> published = new ArrayList<>();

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

		FtpArea mail = mailStore(ctx);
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
		FtpArea store = mail;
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
	private static FtpArea mailStore(ServletContext ctx) {
		String names = ctx.getInitParameter(FshWebListener.MAIL_SETTINGS_PARAM);
		if( names == null || names.trim().isEmpty() ) {
			names = System.getProperty(FshWebListener.MAIL_SETTINGS_PARAM);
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
			return FtpArea.read(files);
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

	/**
	 * The registry the settings name ({@code parley.iam.registry}: the environment, a system property, or the suite's
	 * settings files), made with its no-argument constructor and initialized with this application's prefix
	 * ({@code parley.fsh.web}); it reads its own settings. The users file is {@code parley.fsh.web.file} (the
	 * {@value #USERS_PARAM} context parameter or system property gives it), else {@code parley.iam.registry.file}.
	 * A registry that isn't named or can't be made stops the application: nobody can log in to a shell that has none.
	 */
	private UserRegistry loadRegistry(ServletContext ctx, FtpArea mail) {
		String file = ctx.getInitParameter(USERS_PARAM);
		if( file == null || file.trim().isEmpty() ) {
			file = System.getProperty(USERS_PARAM);
		}
		if( file != null && !file.trim().isEmpty() ) {
			publish(PREFIX + "." + PROPERTY_FILE, file.trim());
		}
		if( mail != null ) {
			// the suite's settings files are the application's: what the registry reads through the properties it is given too
			publishIfUnset(UserRegistry.PROPERTY_REGISTRY, mail.registryClass());
			publishIfUnset(UserRegistry.PROPERTY_REGISTRY + "." + PROPERTY_FILE, mail.registryFile());
		}
		String className = setting(UserRegistry.PROPERTY_REGISTRY);
		if( className == null ) {
			throw fail(ctx, "no user registry: set " + UserRegistry.PROPERTY_REGISTRY + " (the class) and " + UserRegistry.PROPERTY_REGISTRY + "." + PROPERTY_FILE + " or " + USERS_PARAM + " (the users file, for a file registry)", null);
		}
		try {
			UserRegistry registry = (UserRegistry) Class.forName(className).getDeclaredConstructor().newInstance();
			try {
				registry.initialize(PREFIX);
			} catch( IOException | RuntimeException e ) {
				try {
					registry.close();
				} catch( IOException | RuntimeException ignore ) {
					// the first failure is the one to report
				}
				throw e;
			}
			return registry;
		} catch( ReflectiveOperationException | IOException | RuntimeException e ) {
			throw fail(ctx, "can't make the user registry " + className + ": " + e, e);
		}
	}

	private static IllegalStateException fail(ServletContext ctx, String why, Throwable cause) {
		String message = "fsh-web: " + why;
		ctx.log(message);
		return new IllegalStateException(message, cause);
	}

	private static String setting(String name) {
		String v = System.getenv(us.bringardner.parley.core.BaseObject.environmentName(name));
		if( v == null ) {
			v = System.getProperty(name);
		}
		return v == null || v.trim().isEmpty() ? null : v.trim();
	}

	private void publishIfUnset(String name, String value) {
		if( value != null && setting(name) == null ) {
			publish(name, value);
		}
	}

	/** Give the registry a setting that came from the context or the suite's files, until the application stops */
	private void publish(String name, String value) {
		System.setProperty(name, value);
		published.add(name);
	}

	@Override
	public void contextDestroyed(ServletContextEvent event) {
		for( String name : published ) {
			System.clearProperty(name);
		}
		published.clear();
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
