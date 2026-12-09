package us.bringardner.parley.fsh.web;

import java.io.IOException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;

/**
 * The WebSocket a browser's terminal talks to: binary messages are the keys typed (in) and the
 * terminal's output (out); a text message {"resize":{"cols":80,"rows":24}} sets the size.
 * <p>
 * The handshake needs the page's own origin (or one the application allows), a logged-in
 * HTTP session and its CSRF token in the query (<code>?csrf=..</code>).
 *
 * @author Tony Bringardner
 */
public class ShellEndpoint extends Endpoint {

	private static final String SESSION_ID = "fsh.sessionId";
	private static final String USER = "fsh.user";
	private static final String ACCESS = "fsh.access";
	private static final String ADDRESS = "fsh.address";
	private static final String HTTP_SESSION = "fsh.httpSession";
	/** (how long beyond the shell's idle time the login stays: a keep-alive from the page keeps it while the user is active) */
	private static final int SESSION_EXTRA_MINUTES = 10;
	private static final Pattern TIMEOUT = Pattern.compile("\"timeout\"\\s*:\\s*(\\d{1,6})");
	private static final Pattern RESIZE = Pattern.compile("\"cols\"\\s*:\\s*(\\d{1,4}).*?\"rows\"\\s*:\\s*(\\d{1,4})", Pattern.DOTALL);

	private final ServletContext context;
	private volatile WebShell shell;

	/** (the container makes the instances through the configurator) */
	ShellEndpoint(ServletContext context) {
		this.context = context;
	}

	static final class Configurator extends ServerEndpointConfig.Configurator {
		private final ServletContext context;

		Configurator(ServletContext context) {
			this.context = context;
		}

		@Override
		@SuppressWarnings("unchecked")
		public void modifyHandshake(ServerEndpointConfig config, HandshakeRequest request, HandshakeResponse response) {
			// (the container gives each connection its own copy of the user properties)
			HttpSession session = (HttpSession) request.getHttpSession();
			if( session != null && session.getAttribute(AuthServlet.USER) != null ) {
				List<String> tokens = request.getParameterMap().get("csrf");
				if( tokens != null && tokens.size() == 1 && AuthServlet.csrfOk(session, tokens.get(0))
						&& originOk(request, (List<String>) context.getAttribute(FshWebListener.ORIGINS)) ) {
					config.getUserProperties().put(SESSION_ID, session.getId());
					config.getUserProperties().put(HTTP_SESSION, session);
					config.getUserProperties().put(USER, session.getAttribute(AuthServlet.USER).toString());
					Object access = session.getAttribute(AuthServlet.ACCESS);
					config.getUserProperties().put(ACCESS, access instanceof ServerAccess ? access : ServerAccess.NONE);
					Object address = session.getAttribute(AuthServlet.ADDRESS);
					config.getUserProperties().put(ADDRESS, address == null ? "unknown" : address.toString());
				}
			}
		}

		@Override
		@SuppressWarnings("unchecked")
		public <T> T getEndpointInstance(Class<T> endpointClass) {
			return (T) new ShellEndpoint(context);
		}

		private static boolean originOk(HandshakeRequest request, List<String> allowed) {
			List<String> origins = request.getHeaders().get("Origin");
			if( origins == null || origins.isEmpty() ) {
				// not a browser (a browser always sends it)
				return true;
			}
			String origin = origins.get(0);
			List<String> hosts = request.getHeaders().get("Host");
			if( hosts != null && !hosts.isEmpty() ) {
				String h = hosts.get(0);
				if( origin.equals("http://" + h) || origin.equals("https://" + h) ) {
					return true;
				}
			}
			return allowed != null && allowed.contains(origin);
		}
	}

	@Override
	public void onOpen(Session ws, EndpointConfig config) {
		Object sessionId = config.getUserProperties().get(SESSION_ID);
		Object user = config.getUserProperties().get(USER);
		if( sessionId == null || user == null ) {
			close(ws, CloseReason.CloseCodes.VIOLATED_POLICY, "login needed");
			return;
		}
		WebShells shells = (WebShells) context.getAttribute(FshWebListener.SHELLS);
		ws.setMaxBinaryMessageBufferSize(64 * 1024);
		ws.setMaxTextMessageBufferSize(4 * 1024);
		WebShell s;
		try {
			Object access = config.getUserProperties().get(ACCESS);
			Object address = config.getUserProperties().get(ADDRESS);
			ShellSettings settings = (ShellSettings) context.getAttribute(FshWebListener.SETTINGS);
			ServerAccess granted = access instanceof ServerAccess ? (ServerAccess) access : ServerAccess.NONE;
			s = new WebShell(user.toString(), settings.settings(user.toString(), granted), address == null ? "unknown" : address.toString(), granted.all, new WebShell.Sink() {
				@Override
				public void send(byte[] data) throws IOException {
					synchronized (ws) {
						if( ws.isOpen() ) {
							ws.getBasicRemote().sendBinary(java.nio.ByteBuffer.wrap(data));
						}
					}
				}

				@Override
				public void ended() {
					close(ws, CloseReason.CloseCodes.NORMAL_CLOSURE, "the shell ended");
				}
			});
		} catch (IOException e) {
			close(ws, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "can't start the shell");
			return;
		}
		if( shells == null || !shells.add(sessionId.toString(), s) ) {
			s.close();
			close(ws, CloseReason.CloseCodes.TRY_AGAIN_LATER, "too many shells");
			return;
		}
		shell = s;
		ws.addMessageHandler(byte[].class, new MessageHandler.Whole<byte[]>() {
			@Override
			public void onMessage(byte[] data) {
				s.input(data);
			}
		});
		ws.addMessageHandler(String.class, new MessageHandler.Whole<String>() {
			@Override
			public void onMessage(String text) {
				Matcher t = TIMEOUT.matcher(text);
				if( t.find() ) {
					timeout(config, s, shells, Integer.parseInt(t.group(1)));
					return;
				}
				if( text.contains("\"flow\"") ) {
					s.flow(!text.contains("pause"));
					return;
				}
				Matcher m = RESIZE.matcher(text);
				if( m.find() ) {
					s.resize(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
				}
			}
		});
		s.start();
	}

	/** The user's choice of how long the shell may sit idle (minutes): the server's most is the limit. The login outlasts it. */
	private static void timeout(EndpointConfig config, WebShell s, WebShells shells, int minutes) {
		if( shells == null ) {
			return;
		}
		long ms = shells.idleFor(minutes);
		s.setIdleMs(ms);
		Object http = config.getUserProperties().get(HTTP_SESSION);
		if( http instanceof HttpSession ) {
			try {
				((HttpSession) http).setMaxInactiveInterval((int) Math.min(Integer.MAX_VALUE, ms / 1000 + SESSION_EXTRA_MINUTES * 60L));
			} catch (IllegalStateException e) {
				// the login ended meanwhile
			}
		}
	}

	@Override
	public void onClose(Session ws, CloseReason reason) {
		end();
	}

	@Override
	public void onError(Session ws, Throwable error) {
		end();
	}

	private void end() {
		WebShell s = shell;
		if( s != null ) {
			shell = null;
			s.close();
			WebShells shells = (WebShells) context.getAttribute(FshWebListener.SHELLS);
			if( shells != null ) {
				shells.remove(s);
			}
		}
	}

	private static void close(Session ws, CloseReason.CloseCode code, String why) {
		try {
			if( ws.isOpen() ) {
				ws.close(new CloseReason(code, why));
			}
		} catch (IOException e) {
			// already gone
		}
	}
}
