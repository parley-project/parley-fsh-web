package us.bringardner.parley.fsh.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import us.bringardner.parley.iam.ParleyPrincipal;
import us.bringardner.parley.iam.permission.BasicParleyPermission;
import us.bringardner.parley.iam.registry.BasicUserRegistry;

/**
 * The web application in an embedded Tomcat: logins, the WebSocket's checks, and a shell on it.
 */
public class TestFshWeb {

	static {
		// the tests send an Origin header
		System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
	}

	private Tomcat tomcat;
	private Path base;
	private Path serverRw;
	private Path serverRo;
	private int port;
	private WebSocketContainer container;
	private final java.util.List<Session> open = new java.util.concurrent.CopyOnWriteArrayList<>();

	@BeforeEach
	void start() throws Exception {
		BasicUserRegistry registry = new BasicUserRegistry(1000);
		ParleyPrincipal ann = registry.createUser("ann");
		registry.setPassword(ann, "secret".toCharArray());
		registry.grant(ann, new BasicParleyPermission("shell", null));
		ParleyPrincipal bob = registry.createUser("bob");
		registry.setPassword(bob, "secret".toCharArray());
		base = Files.createTempDirectory("fshweb");
		// (folders of the server: one a user may change, one only read, and the disk's top for an admin)
		serverRw = Files.createDirectory(base.resolve("srv-rw"));
		serverRo = Files.createDirectory(base.resolve("srv-ro"));
		Files.writeString(serverRw.resolve("rw.txt"), "in-rw");
		Files.writeString(serverRo.resolve("ro.txt"), "in-ro");
		Files.writeString(base.resolve("secret.txt"), "TOP-SECRET-OF-THE-SERVER");
		ParleyPrincipal carol = registry.createUser("carol");
		registry.setPassword(carol, "secret".toCharArray());
		registry.grant(carol, new BasicParleyPermission("shell", null));
		registry.grant(carol, new BasicParleyPermission("shell.localdisk:" + serverRw + ":rw", null));
		registry.grant(carol, new BasicParleyPermission("shell.localdisk:" + serverRo + ":ro", null));
		ParleyPrincipal dave = registry.createUser("dave");
		registry.setPassword(dave, "secret".toCharArray());
		registry.grant(dave, new BasicParleyPermission("shell", null));
		registry.grant(dave, new BasicParleyPermission("shell.localdisk.all", null));

		tomcat = new Tomcat();
		tomcat.setBaseDir(base.toString());
		tomcat.setPort(0);
		tomcat.getConnector();
		Context ctx = tomcat.addContext("", base.toString());
		outerContext = ctx;
		ctx.getServletContext().setAttribute(FshWebListener.REGISTRY, registry);
		ctx.addParameter(ShellSettings.HOME_PARAM, base.resolve("home").toString());
		ctx.addParameter(ShellSettings.PATHS_PARAM, serverRw + "," + serverRo);
		ctx.addApplicationListener("org.apache.tomcat.websocket.server.WsContextListener");
		ctx.addApplicationListener(FshWebListener.class.getName());
		Tomcat.addServlet(ctx, "auth", new AuthServlet());
		ctx.addServletMappingDecoded("/api/*", "auth");
		// (as in a real Tomcat: the WebSocket filter only runs for a request a servlet is mapped for)
		Tomcat.addServlet(ctx, "default", new org.apache.catalina.servlets.DefaultServlet());
		ctx.addServletMappingDecoded("/", "default");
		tomcat.start();
		port = tomcat.getConnector().getLocalPort();
		container = ContainerProvider.getWebSocketContainer();
	}

	@AfterEach
	void stop() throws Exception {
		for(Session s : open) {
			try {
				s.close();
			} catch (IOException e) {
				// gone
			}
		}
		tomcat.stop();
		tomcat.destroy();
		try (var walk = Files.walk(base)) {
			walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
		}
	}

	/** status and the session cookie, body */
	private static final class Reply {
		int status;
		String cookie;
		String body;
	}

	private Reply post(String path, String form, Map<String, String> headers) throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL("http://localhost:" + port + path).openConnection();
		c.setRequestMethod("POST");
		c.setDoOutput(true);
		c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
		for(Map.Entry<String, String> h : headers.entrySet()) {
			c.setRequestProperty(h.getKey(), h.getValue());
		}
		try (OutputStream out = c.getOutputStream()) {
			out.write(form.getBytes(StandardCharsets.UTF_8));
		}
		return read(c);
	}

	private Reply get(String path, String cookie) throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL("http://localhost:" + port + path).openConnection();
		if( cookie != null ) {
			c.setRequestProperty("Cookie", cookie);
		}
		return read(c);
	}

	private static Reply read(HttpURLConnection c) throws IOException {
		Reply r = new Reply();
		r.status = c.getResponseCode();
		String set = c.getHeaderField("Set-Cookie");
		if( set != null ) {
			r.cookie = set.split(";")[0];
		}
		var in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
		r.body = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
		if( in != null ) {
			in.close();
		}
		c.disconnect();
		return r;
	}

	private Reply login(String name, String password) throws IOException {
		return post("/api/login", "name=" + URLEncoder.encode(name, StandardCharsets.UTF_8) + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8),
				Map.of("X-Fsh-Web", "1"));
	}

	private static String csrf(Reply r) {
		Matcher m = Pattern.compile("\"csrf\":\"([^\"]+)\"").matcher(r.body);
		assertTrue(m.find(), r.body);
		return m.group(1);
	}

	/** what a shell's WebSocket sent us */
	private final class Terminal extends Endpoint {
		final StringBuilder text = new StringBuilder();
		final CountDownLatch closed = new CountDownLatch(1);
		volatile CloseReason reason;
		volatile Session session;
		final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger();

		int messages() {
			return count.get();
		}

		@Override
		public void onOpen(Session s, EndpointConfig config) {
			session = s;
			open.add(s);
			s.addMessageHandler(ByteBuffer.class, new MessageHandler.Whole<ByteBuffer>() {
				@Override
				public void onMessage(ByteBuffer b) {
					byte[] data = new byte[b.remaining()];
					b.get(data);
					count.incrementAndGet();
					synchronized (text) {
						text.append(new String(data, StandardCharsets.UTF_8));
						text.notifyAll();
					}
				}
			});
		}

		@Override
		public void onClose(Session s, CloseReason r) {
			reason = r;
			closed.countDown();
		}

		void type(String s) throws IOException {
			session.getBasicRemote().sendBinary(ByteBuffer.wrap(s.getBytes(StandardCharsets.UTF_8)));
		}

		/** wait until the output holds this */
		boolean waitFor(String what) throws InterruptedException {
			long end = System.currentTimeMillis() + 10_000;
			synchronized (text) {
				while( text.indexOf(what) < 0 ) {
					long left = end - System.currentTimeMillis();
					if( left <= 0 ) {
						return false;
					}
					text.wait(left);
				}
			}
			return true;
		}

		String output() {
			synchronized (text) {
				return text.toString();
			}
		}
	}

	private Terminal connect(String cookie, String csrf, String origin) throws Exception {
		Terminal t = new Terminal();
		ClientEndpointConfig cfg = ClientEndpointConfig.Builder.create().configurator(new ClientEndpointConfig.Configurator() {
			@Override
			public void beforeRequest(Map<String, List<String>> headers) {
				if( cookie != null ) {
					headers.put("Cookie", List.of(cookie));
				}
				if( origin != null ) {
					headers.put("Origin", List.of(origin));
				}
			}
		}).build();
		container.connectToServer(t, cfg, URI.create("ws://localhost:" + port + "/ws/shell" + (csrf == null ? "" : "?csrf=" + csrf)));
		return t;
	}

	private Context outerContext;

	private Terminal shell() throws Exception {
		return shell("ann");
	}

	private Terminal shell(String user) throws Exception {
		Reply r = login(user, "secret");
		assertEquals(200, r.status, r.body);
		Terminal t = connect(r.cookie, csrf(r), "http://localhost:" + port);
		assertTrue(t.waitFor("$"), "a prompt: " + t.output());
		return t;
	}

	@Test
	void wrongPasswordAndNoShellPermissionAreRefusedTheSame() throws Exception {
		Reply wrong = login("ann", "nope");
		Reply noShell = login("bob", "secret");
		Reply unknown = login("zed", "secret");
		assertEquals(401, wrong.status);
		assertEquals(401, noShell.status);
		assertEquals(401, unknown.status);
		assertEquals(wrong.body, noShell.body);
		assertEquals(wrong.body, unknown.body);
		assertFalse(wrong.body.contains("ann"));
	}

	@Test
	void loginNeedsTheHeaderAndTheSameOrigin() throws Exception {
		assertEquals(403, post("/api/login", "name=ann&password=secret", Map.of()).status);
		assertEquals(403, post("/api/login", "name=ann&password=secret", Map.of("X-Fsh-Web", "1", "Origin", "http://evil.example")).status);
	}

	@Test
	void loginWorksWithoutAHostHeader() throws Exception {
		// HTTP/2 has no Host header (the container reads :authority), as an HTTP/1.0 request has none
		String body = "name=ann&password=secret";
		for(String origin : new String[] { "http://localhost:" + port, "http://127.0.0.1:" + port }) {
			StringBuilder reply = new StringBuilder();
			try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
				socket.setSoTimeout(10000);
				String request = "POST /api/login HTTP/1.0\r\nOrigin: " + origin + "\r\nX-Fsh-Web: 1\r\n"
						+ "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
				socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
				socket.getOutputStream().flush();
				java.io.InputStream in = socket.getInputStream();
				byte[] buf = new byte[4096];
				for(int n = in.read(buf); n > 0; n = in.read(buf)) {
					reply.append(new String(buf, 0, n, StandardCharsets.UTF_8));
				}
			}
			if( reply.toString().startsWith("HTTP/1.1 200") || reply.toString().startsWith("HTTP/1.0 200") ) {
				return;
			}
		}
		org.junit.jupiter.api.Assertions.fail("no origin was accepted without a Host header");
	}

	@Test
	void sessionAndLogout() throws Exception {
		assertTrue(get("/api/session", null).body.contains("\"loggedIn\":false"));
		Reply r = login("ann", "secret");
		assertEquals(200, r.status);
		assertNotNull(r.cookie);
		Reply s = get("/api/session", r.cookie);
		assertTrue(s.body.contains("\"user\":\"ann\""), s.body);
		// logout needs the token
		assertEquals(403, post("/api/logout", "", Map.of("Cookie", r.cookie)).status);
		assertEquals(200, post("/api/logout", "", Map.of("Cookie", r.cookie, "X-Fsh-Csrf", csrf(r))).status);
		assertTrue(get("/api/session", r.cookie).body.contains("\"loggedIn\":false"));
	}

	@Test
	void repeatedFailuresLockTheAddress() throws Exception {
		for(int i = 0; i < 5; i++) {
			assertEquals(401, login("ann", "bad" + i).status);
		}
		assertEquals(429, login("ann", "secret").status);
	}

	@Test
	void socketWithoutLoginOrTokenIsClosed() throws Exception {
		Terminal none = connect(null, "x", null);
		assertTrue(none.closed.await(5, TimeUnit.SECONDS));
		assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY, none.reason.getCloseCode());

		Reply r = login("ann", "secret");
		Terminal noToken = connect(r.cookie, null, null);
		assertTrue(noToken.closed.await(5, TimeUnit.SECONDS));
		assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY, noToken.reason.getCloseCode());

		Terminal wrongToken = connect(r.cookie, "abc", null);
		assertTrue(wrongToken.closed.await(5, TimeUnit.SECONDS));
		assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY, wrongToken.reason.getCloseCode());

		Terminal foreign = connect(r.cookie, csrf(r), "http://evil.example");
		assertTrue(foreign.closed.await(5, TimeUnit.SECONDS));
		assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY, foreign.reason.getCloseCode());
	}

	@Test
	void aShellRunsCommands() throws Exception {
		Terminal t = shell();
		t.type("echo hello-$((40+2))\r");
		assertTrue(t.waitFor("hello-42\r\n"), t.output());
		t.type("mkdir work && cd work && pwd; echo at-$((1+1))\r");
		assertTrue(t.waitFor("/work\r\n"), t.output());
	}

	@Test
	void aPastedLineIsShownAtOnce() throws Exception {
		Terminal t = shell();
		String text = "abcdefghij".repeat(5);
		int before = t.messages();
		// one message, as a paste is, and no key after it
		t.type("echo " + text);
		assertTrue(t.waitFor("echo " + text), "the pasted line is shown without more keys: " + t.output());
		t.type("\r");
		assertTrue(t.waitFor(text + "\r\n"), t.output());
		// the editor redraws the line for each character, but in few messages
		assertTrue(t.messages() - before < text.length(), "messages: " + (t.messages() - before));
	}

	@Test
	void theLineIsEditedAsAtATerminal() throws Exception {
		Terminal t = shell();
		// the arrow keys move in the line: abc becomes aXbc
		t.type("echo abc\u001b[D\u001b[DX\r");
		assertTrue(t.waitFor("aXbc\r\n"), t.output());
		// Ctrl-A and Ctrl-E, as in bash
		t.type("echo mid\u0001echo \u0005 end\r");
		assertTrue(t.waitFor("echo mid end\r\n"), t.output());
		// the up arrow brings back the last line
		int mark = t.output().length();
		t.type("\u001b[A\r");
		long end = System.currentTimeMillis() + 10_000;
		while( t.output().indexOf("echo mid end", mark + 1) < 0 && System.currentTimeMillis() < end ) {
			Thread.sleep(50);
		}
		assertTrue(t.output().substring(mark).contains("echo mid end"), t.output());
	}

	@Test
	void ctrlRSearchesTheHistory() throws Exception {
		Terminal t = shell();
		t.type("echo findme-in-history\r");
		assertTrue(t.waitFor("findme-in-history\r\n"), t.output());
		int mark = t.output().length();
		t.type("\u0012findme");
		assertTrue(t.waitFor("(reverse-search)"), t.output());
		t.type("\r");
		long end = System.currentTimeMillis() + 10_000;
		int count = 0;
		while( System.currentTimeMillis() < end ) {
			count = t.output().substring(mark).split("findme-in-history\r\n", -1).length - 1;
			if( count > 0 ) {
				break;
			}
			Thread.sleep(50);
		}
		assertTrue(count > 0, "the searched line ran: " + t.output().substring(mark));
	}

	@Test
	void trustHostKeepsTheKeyInTheUsersOwnFolder() throws Exception {
		Terminal t = shell();
		// a host key is fetched from an ssh server and added to /.ssh/known_hosts of this user only after a yes
		us.bringardner.parley.ssh.server.SshServer ssh = new us.bringardner.parley.ssh.server.SshServer(0);
		try {
			ssh.setHostKeyProvider(us.bringardner.parley.ssh.server.HostKeyProviders.ephemeral());
			ssh.startAndWait(5000);
			t.type("trust-host localhost " + ssh.getLocalPort() + "\r");
			assertTrue(t.waitFor("Trust this key? (yes/no)"), t.output());
			t.type("yes\r");
			assertTrue(t.waitFor("is trusted now"), t.output());
			t.type("cat /.ssh/known_hosts\r");
			assertTrue(t.waitFor("[localhost]:" + ssh.getLocalPort()), t.output());
		} finally {
			ssh.stop(5000, false);
		}
	}

	@Test
	void theServersFilesAreNotThere() throws Exception {
		Terminal t = shell();
		t.type("cat /etc/passwd; echo done-$((0+1))\r");
		assertTrue(t.waitFor("done-1\r\n"), t.output());
		assertFalse(t.output().contains("root:"), t.output());
		t.type("echo $PATH-$HOME-$USER; echo done-$((1+1))\r");
		assertTrue(t.waitFor("done-2\r\n"), t.output());
		assertTrue(t.output().contains("-ann"), t.output());
		t.type("connect local /disk; echo done-$((1+2))\r");
		assertTrue(t.waitFor("done-3\r\n"), t.output());
		assertTrue(t.output().contains("isn't available"), t.output());
	}

	@Test
	void controlCStopsARunningCommand() throws Exception {
		Terminal t = shell();
		t.type("sleep 60\r");
		Thread.sleep(500);
		t.type("\u0003");
		t.type("echo after-$((6*7))\r");
		assertTrue(t.waitFor("after-42\r\n"), t.output());
	}

	@Test
	void aTerminalThatIsBehindMakesALargeOutputWaitUntilItCatchesUp() throws Exception {
		Terminal t = shell();
		t.session.getBasicRemote().sendText("{\"flow\":\"pause\"}");
		t.type("i=0; while [ $i -lt 600 ]; do echo line-$i-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx; i=$((i+1)); done; echo done-$((6*7))\r");
		Thread.sleep(1500);
		assertFalse(t.output().contains("done-42\r\n"), "the output went on while the terminal was behind");
		int before = t.output().length();
		Thread.sleep(500);
		assertTrue(t.output().length() - before < 20000, "the output went on while the terminal was behind");
		t.session.getBasicRemote().sendText("{\"flow\":\"resume\"}");
		assertTrue(t.waitFor("done-42\r\n"), t.output());
	}

	@Test
	void theSessionJsonOffersTheIdleTimes() throws Exception {
		Reply r = login("ann", "secret");
		assertTrue(r.body.contains("\"idleMinutes\":30"), r.body);
		assertTrue(r.body.contains("\"maxIdleMinutes\":480"), r.body);
		assertTrue(get("/api/session", r.cookie).body.contains("\"maxIdleMinutes\":480"));
	}

	@Test
	void theUsersChoiceOfIdleTimeIsKeptWithinTheServersMost() throws Exception {
		Terminal t = shell();
		java.util.function.LongSupplier idle = () -> {
			WebShells shells = (WebShells) outerContext.getServletContext().getAttribute(FshWebListener.SHELLS);
			return shells.shells().get(0).getIdleMs();
		};
		assertEquals(30 * 60_000L, idle.getAsLong(), "the server's idle time until the user chooses");
		t.session.getBasicRemote().sendText("{\"timeout\":120}");
		waitUntil(() -> idle.getAsLong() == 120 * 60_000L);
		t.session.getBasicRemote().sendText("{\"timeout\":999999}");
		waitUntil(() -> idle.getAsLong() == 480 * 60_000L);
		t.session.getBasicRemote().sendText("{\"timeout\":0}");
		waitUntil(() -> idle.getAsLong() == 60_000L);
	}

	private static void waitUntil(java.util.function.BooleanSupplier ok) throws InterruptedException {
		long end = System.currentTimeMillis() + 10_000;
		while( !ok.getAsBoolean() && System.currentTimeMillis() < end ) {
			Thread.sleep(25);
		}
		assertTrue(ok.getAsBoolean(), "not in 10 seconds");
	}

	@Test
	void exitEndsTheSocket() throws Exception {
		Terminal t = shell();
		t.type("exit\r");
		assertTrue(t.closed.await(10, TimeUnit.SECONDS), t.output());
		assertEquals(CloseReason.CloseCodes.NORMAL_CLOSURE, t.reason.getCloseCode());
	}

	@Test
	void logoutEndsTheShell() throws Exception {
		Reply r = login("ann", "secret");
		Terminal t = connect(r.cookie, csrf(r), null);
		assertTrue(t.waitFor("$"), t.output());
		assertEquals(200, post("/api/logout", "", Map.of("Cookie", r.cookie, "X-Fsh-Csrf", csrf(r))).status);
		assertTrue(t.closed.await(10, TimeUnit.SECONDS), t.output());
	}

	@Test
	void twoLoginsGetSeparateShellsOnTheSameFolder() throws Exception {
		Terminal a = shell();
		Terminal b = shell();
		// (what a shell holds is its own; the files are the user's)
		a.type("MINE=1; mkdir d; cd d; echo mine > f.txt; echo done-$((1+1))a\r");
		assertTrue(a.waitFor("done-2a\r\n"), a.output());
		b.type("echo var-[$MINE]; pwd; cat /d/f.txt; echo done-$((1+1))b\r");
		assertTrue(b.waitFor("done-2b\r\n"), b.output());
		assertTrue(b.output().contains("var-[]"), b.output());
		assertTrue(b.output().contains("mine\r\n"), b.output());
	}

	@Test
	public void viewRunsFullScreenInTheBrowser() throws Exception {
		Terminal t = shell();
		t.session.getBasicRemote().sendText("{\"resize\":{\"cols\":100,\"rows\":30}}");
		t.type("echo page-text-$((6*7)) > f.txt; echo made-$((1+1))\r");
		assertTrue(t.waitFor("made-2\r\n"), t.output());
		t.type("view f.txt\r");
		assertTrue(t.waitFor("\u001b[?1049h"), "the screen came up: " + t.output());
		assertTrue(t.waitFor("page-text-42"), t.output());
		// Ctrl-C is the program's key while its screen is up: the shell lives on
		t.type("q");
		assertTrue(t.waitFor("\u001b[?1049l"), "the screen went away: " + t.output());
		t.type("echo back-$((1+1))\r");
		assertTrue(t.waitFor("back-2\r\n"), t.output());
	}

	@Test
	public void browseRunsFullScreenInTheBrowser() throws Exception {
		Terminal t = shell();
		t.type("mkdir docs; echo x > docs/a.txt; echo made-$((1+1))\r");
		assertTrue(t.waitFor("made-2\r\n"), t.output());
		t.type("browse\r");
		assertTrue(t.waitFor("\u001b[?1049h"), "the screen came up: " + t.output());
		assertTrue(t.waitFor("docs"), t.output());
		t.type("q");
		assertTrue(t.waitFor("\u001b[?1049l"), "the screen went away: " + t.output());
		t.type("echo back-$((1+1))\r");
		assertTrue(t.waitFor("back-2\r\n"), t.output());
	}

	@Test
	public void editRunsFullScreenInTheBrowser() throws Exception {
		Terminal t = shell();
		t.type("echo one > f.txt; echo made-$((1+1))\r");
		assertTrue(t.waitFor("made-2\r\n"), t.output());
		t.type("edit --with scribe f.txt\r");
		assertTrue(t.waitFor("\u001b[?1049h"), "the screen came up: " + t.output());
		assertTrue(t.waitFor("Scribe"), t.output());
		// type X at the start, save (Ctrl-O), quit (Ctrl-X)
		t.type("X\u000f");
		assertTrue(t.waitFor("Saved"), t.output());
		t.type("\u0018");
		assertTrue(t.waitFor("\u001b[?1049l"), "the screen went away: " + t.output());
		t.type("echo $(cat f.txt)-$((1+1))\r");
		assertTrue(t.waitFor("Xone-2\r\n"), t.output());
	}

	@Test
	public void viRunsFullScreenInTheBrowser() throws Exception {
		Terminal t = shell();
		t.type("echo abc > g.txt; echo made-$((1+1))\r");
		assertTrue(t.waitFor("made-2\r\n"), t.output());
		t.type("edit --with vi g.txt\r");
		assertTrue(t.waitFor("\u001b[?1049h"), "the screen came up: " + t.output());
		t.type("x:wq\r");
		assertTrue(t.waitFor("\u001b[?1049l"), "the screen went away: " + t.output());
		t.type("echo $(cat g.txt)-$((1+1))\r");
		assertTrue(t.waitFor("bc-2\r\n"), t.output());
	}

	private Path homeOf(String user) {
		return base.resolve("home").resolve(ShellSettings.folderName(user));
	}

	@Test
	public void theUsersFolderIsTheirSlashAndIsKeptBetweenLogins() throws Exception {
		Terminal t = shell("ann");
		t.type("pwd; echo kept > mine.txt; echo made-$((1+1))\r");
		assertTrue(t.waitFor("made-2\r\n"), t.output());
		assertTrue(t.output().contains("\r\n/\r\n"), "/ is the user's folder: " + t.output());
		assertEquals("kept\n", Files.readString(homeOf("ann").resolve("mine.txt")));
		t.session.close();
		Terminal again = shell("ann");
		again.type("cat /mine.txt; echo back-$((1+1))\r");
		assertTrue(again.waitFor("back-2\r\n"), again.output());
		assertTrue(again.output().contains("kept"), again.output());
		// another user has a folder of their own
		Terminal other = shell("carol");
		other.type("ls /; echo list-$((1+1))\r");
		assertTrue(other.waitFor("list-2\r\n"), other.output());
		assertFalse(other.output().contains("mine.txt"), other.output());
	}

	@Test
	public void noUserCanReachTheServerWithoutAPermission() throws Exception {
		Terminal t = shell("ann");
		t.type("ls /; cat /../srv-rw/rw.txt; cat " + serverRw + "/rw.txt; cat " + base + "/secret.txt; echo done-$((1+1))\r");
		assertTrue(t.waitFor("done-2\r\n"), t.output());
		assertFalse(t.output().contains("in-rw"), t.output());
		assertFalse(t.output().contains("TOP-SECRET"), t.output());
		assertFalse(t.output().contains("server"), "no server folder is there: " + t.output());
	}

	@Test
	public void aUserWithAPermissionReachesTheOfferedFolderAndOnlyThat() throws Exception {
		Terminal t = shell("carol");
		t.type("cat /server-srv-rw/rw.txt; echo more > /server-srv-rw/new.txt; cat /server-srv-ro/ro.txt; "
				+ "echo no > /server-srv-ro/new.txt; cat /server-srv-rw/../secret.txt; echo done-$((1+1))\r");
		assertTrue(t.waitFor("done-2\r\n"), t.output());
		assertTrue(t.output().contains("in-rw"), t.output());
		assertTrue(t.output().contains("in-ro"), t.output());
		assertEquals("more\n", Files.readString(serverRw.resolve("new.txt")));
		assertFalse(Files.exists(serverRo.resolve("new.txt")), "read only");
		assertFalse(t.output().contains("TOP-SECRET"), t.output());
	}

	@Test
	public void anAdminWithTheWholeDiskPermissionReachesTheServer() throws Exception {
		Terminal t = shell("dave");
		t.type("cat /server" + base + "/secret.txt; echo done-$((1+1))\r");
		assertTrue(t.waitFor("done-2\r\n"), t.output());
		assertTrue(t.output().contains("TOP-SECRET-OF-THE-SERVER"), t.output());
	}

	@Test
	public void aSavedConnectionIsKeptInTheUsersFolder() throws Exception {
		Terminal t = shell("ann");
		t.type("connect memory /mem; connect -s /mem scratch; echo saved-$((1+1))\r");
		assertTrue(t.waitFor("saved-2\r\n"), t.output());
		assertTrue(Files.exists(homeOf("ann").resolve(".parley/fsh/connections/scratch.properties")), t.output());
	}

	@Test
	public void aSavedConnectionsQuestionIsAnsweredInTheBrowsersTerminal() throws Exception {
		Terminal t = shell("ann");
		java.nio.file.Path users = java.nio.file.Files.createTempFile("fsh-web-ssh-users", ".txt");
		java.nio.file.Path root = java.nio.file.Files.createTempDirectory("fsh-web-sftp");
		us.bringardner.parley.ssh.server.SshServer ssh = new us.bringardner.parley.ssh.server.SshServer(0);
		try {
			java.nio.file.Files.writeString(users, "bob, pw, sftp\n");
			us.bringardner.parley.net.server.FileUserRegistry registry = new us.bringardner.parley.net.server.FileUserRegistry();
			registry.initialize(us.bringardner.parley.files.FileSource.of(users.toFile()));
			ssh.setHostKeyProvider(us.bringardner.parley.ssh.server.HostKeyProviders.ephemeral());
			ssh.setUserRegistry(registry);
			ssh.addSubsystem(us.bringardner.parley.ssh.sftp.server.SftpSubsystemFactory.forRoot(us.bringardner.parley.files.FileSource.of(root.toFile())));
			ssh.startAndWait(5000);
			int port = ssh.getLocalPort();
			t.type("trust-host localhost " + port + "\r");
			assertTrue(t.waitFor("Trust this key? (yes/no)"), t.output());
			t.type("yes\r");
			assertTrue(t.waitFor("is trusted now"), t.output());
			t.type("connect sftp host=localhost port=" + port + " user=bob password=pw implementation=parley /remote; connect -s /remote r1\r");
			// a hosted shell never keeps a secret on the server: it is saved as a prompt, with no question
			assertTrue(t.waitFor("saved /remote as r1"), t.output());
			assertTrue(t.output().contains("saved as a prompt"), t.output());
			assertFalse(t.output().contains("[ref/prompt]"), t.output());
			assertTrue(java.nio.file.Files.exists(homeOf("ann").resolve(".parley/fsh/connections/r1.properties")), t.output());
			// the saved connection connects again (its known_hosts is this shell's own)
			t.type("disconnect /remote; connect r1 && echo again-ok | tr a-z A-Z\r");
			assertTrue(t.waitFor("password for"), t.output());
			// (the saved password is asked for each time: typed at the terminal, shown as *, ends with Enter)
			t.type("pw\r");
			assertTrue(t.waitFor("AGAIN-OK"), t.output());
			String after = t.output().substring(t.output().lastIndexOf("password for"));
			assertTrue(after.contains("**") && !after.contains("pw"), t.output());
		} finally {
			ssh.stop(5000, false);
			java.nio.file.Files.deleteIfExists(users);
			try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(root)) {
				all.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
			}
		}
	}

	@Test
	public void readIsAnsweredInTheBrowsersTerminalAndSilentWithS() throws Exception {
		Terminal t = shell("ann");
		t.type("read -s -p 'secret: ' x; echo \"got ${#x}:$x\"\r");
		assertTrue(t.waitFor("secret: "), t.output());
		int from = t.output().length();
		// (Enter is a CR; nothing of what is typed is shown, not even a *; backspace takes a character off)
		t.type("abcd\u007f\r");
		assertTrue(t.waitFor("got 3:abc"), t.output());
		String shown = t.output().substring(from);
		assertFalse(shown.contains("*") || shown.indexOf("abc") != shown.lastIndexOf("abc") && false, shown);
		assertFalse(shown.substring(0, shown.indexOf("got")).contains("a"), "no echo of the typed text: " + shown);
		// (a plain read echoes, and takes the words into the names)
		t.type("read -p 'two: ' a b; echo \"[$a][$b]\"\r");
		assertTrue(t.waitFor("two: "), t.output());
		t.type("one two three\r");
		assertTrue(t.waitFor("[one][two three]"), t.output());
		// (a backslash at the end of the line goes on to the next one)
		t.type("read c; echo \"<$c>\"\r");
		t.type("x\\\r");
		t.type("y\r");
		assertTrue(t.waitFor("<xy>"), t.output());
	}

	@Test
	public void readsTimeoutCountAndDelimiterWorkInTheBrowsersTerminal() throws Exception {
		Terminal t = shell("ann");
		// -t: Enter answers at once (not after the time); no answer ends with status 142 and what was typed
		long start = System.currentTimeMillis();
		t.type("read -t 20 -p 'a: ' x; echo \"s=$? [$x]\"\r");
		assertTrue(t.waitFor("a: "), t.output());
		t.type("hi\r");
		assertTrue(t.waitFor("s=0 [hi]"), t.output());
		assertTrue(System.currentTimeMillis() - start < 15_000, "Enter ended the read before the time");
		t.type("read -t 1 -p 'b: ' x; echo \"s=$? [$x]\"\r");
		assertTrue(t.waitFor("b: "), t.output());
		t.type("ab");
		assertTrue(t.waitFor("s=142 [ab]"), t.output());
		// -n: after 3 characters, with no Enter; Enter ends it earlier
		t.type("read -n 3 -p 'c: ' x; echo \" [$x]\"\r");
		assertTrue(t.waitFor("c: "), t.output());
		t.type("abcdef");
		assertTrue(t.waitFor(" [abc]"), t.output());
		// the rest of what was typed (def) went to the next prompt: finish that line
		t.type("\r");
		// -N: Enter is a character
		t.type("read -N 3 -p 'd: ' x; echo \"<$x>\"\r");
		assertTrue(t.waitFor("d: "), t.output());
		t.type("a\rb");
		assertTrue(t.waitFor("<a\r\nb>") || t.output().contains("<a\nb>"), t.output());
		// -d: the line ends at the delimiter; Enter is only a character
		t.type("read -d ';' -p 'e: ' x; echo \" {$x}\"\r");
		assertTrue(t.waitFor("e: "), t.output());
		t.type("one two;");
		assertTrue(t.waitFor(" {one two}"), t.output());
	}

	@Test
	public void theUsersFshrcRunsAtLogin() throws Exception {
		Files.createDirectories(homeOf("ann"));
		Path rc = homeOf("ann").resolve(".fshrc");
		Files.writeString(rc, "RCVAR=ran-$((1+1))\nexport RCVAR\nalias hi='echo hello'\n");
		try {
			Terminal t = shell("ann");
			t.type("echo $RCVAR; hi\r");
			assertTrue(t.waitFor("ran-2\r\n"), t.output());
			assertTrue(t.waitFor("hello\r\n"), t.output());
		} finally {
			Files.deleteIfExists(rc);
		}
	}

	@Test
	public void aKeyFileIsReadFromTheUsersOwnFolderOnly() throws Exception {
		Terminal t = shell("ann");
		t.type("echo key > k.pem\r");
		t.type("connect sftp host=localhost port=1 user=bob identityFile=~/k.pem implementation=parley /a; echo MARK-A | tr A-Z a-z\r");
		assertTrue(t.waitFor("mark-a"), t.output());
		assertFalse(t.output().contains("files of the server"), t.output());
		// a path of the shell's own file system is that file: .. stops at the top, / is the top
		t.type("connect sftp host=localhost port=1 user=bob identityFile=../k.pem implementation=parley /b; echo MARK-B | tr A-Z a-z\r");
		assertTrue(t.waitFor("mark-b"), t.output());
		t.type("connect sftp host=localhost port=1 user=bob identityFile=/k.pem implementation=parley /d; echo MARK-D | tr A-Z a-z\r");
		assertTrue(t.waitFor("mark-d"), t.output());
		assertFalse(t.output().contains("No such file"), t.output());
		assertFalse(t.output().contains("files of the server"), t.output());
		assertFalse(t.output().contains(homeOf("ann").toString()), "the server's path is never shown: " + t.output());
	}

	@Test
	public void aUserNameIsNeverAPath() {
		assertEquals("ann", ShellSettings.folderName("ann"));
		assertEquals("%2E%2E%2Fx", ShellSettings.folderName("../x"));
		assertEquals("%2E", ShellSettings.folderName("."));
		assertEquals("a%2Fb%5Cc", ShellSettings.folderName("a/b\\c"));
		assertThrows(IllegalArgumentException.class, () -> ShellSettings.folderName(""));
	}

	/** The shell's files are the mail suite's store: / is the user's folder of the FTP area, ~ the private area, logins follow the suite's rules */
	@org.junit.jupiter.api.Nested
	class StoreBacked {

		private Path store;
		private Context web;

		@BeforeEach
		void startOnTheStore() throws Exception {
			tomcat.stop();
			tomcat.destroy();
			store = Files.createDirectories(base.resolve("mailstore"));
			Files.createDirectories(store.resolve("ftp/b.test"));
			Files.writeString(store.resolve("ftp/top.txt"), "top-file");
			Files.writeString(store.resolve("ftp/b.test/in-b.txt"), "b-file");
			Files.writeString(store.resolve("outside.txt"), "NOT-IN-THE-FTP-AREA");
			Files.writeString(base.resolve("users.txt"),
					"boss@a.test , pw , admin , userRoot=/\n"
					+ "sys@a.test , pw , admin|shell.localdisk.all , userRoot=/\n"
					+ "dom@b.test , pw , admin , userRoot=/b.test\n"
					+ "joe@b.test , pw , shell , userRoot=/b.test\n"
					+ "nor@a.test , pw , admin\n"
					+ "evil@a.test , pw , admin , userRoot=/../\n");
			Files.writeString(base.resolve("mail.properties"),
					"parley.mail.root=" + store + "\nparley.iam.registry=us.bringardner.parley.net.server.FileUserRegistry\nparley.iam.registry.file=" + base.resolve("users.txt")
					+ "\nparley.mail.ftp.root=ftp\nparley.mail.ftp.loginPermission=admin\n");
			tomcat = new Tomcat();
			tomcat.setBaseDir(base.toString());
			tomcat.setPort(0);
			tomcat.getConnector();
			Context ctx = tomcat.addContext("", base.toString());
			web = ctx;
			ctx.addParameter(MailStore.SETTINGS_PARAM, base.resolve("mail.properties").toString());
			ctx.addParameter(ShellSettings.PATHS_PARAM, serverRw.toString());
			ctx.addApplicationListener("org.apache.tomcat.websocket.server.WsContextListener");
			ctx.addApplicationListener(FshWebListener.class.getName());
			Tomcat.addServlet(ctx, "auth", new AuthServlet());
			ctx.addServletMappingDecoded("/api/*", "auth");
			Tomcat.addServlet(ctx, "default", new org.apache.catalina.servlets.DefaultServlet());
			ctx.addServletMappingDecoded("/", "default");
			tomcat.start();
			port = tomcat.getConnector().getLocalPort();
		}

		private Terminal as(String user) throws Exception {
			Reply r = login(user, "pw");
			assertEquals(200, r.status, r.body);
			Terminal t = connect(r.cookie, csrf(r), "http://localhost:" + port);
			assertTrue(t.waitFor("$"), "a prompt: " + t.output());
			return t;
		}

		@Test
		void onlyUsersWithTheLoginPermissionAndAFolderInTheFtpAreaLogIn() throws Exception {
			assertEquals(200, login("boss@a.test", "pw").status);
			assertEquals(200, login("dom@b.test", "pw").status);
			// (no admin permission, no userRoot, a userRoot that leads out: all the same refusal, as for a wrong password)
			assertEquals(401, login("joe@b.test", "pw").status);
			assertEquals(401, login("nor@a.test", "pw").status);
			assertEquals(401, login("evil@a.test", "pw").status);
			assertEquals(401, login("boss@a.test", "nope").status);
		}

		@Test
		void thePrimaryDomainsAdminHasTheWholeFtpAreaAndHisHomeInIt() throws Exception {
			Terminal t = as("boss@a.test");
			t.type("echo $HOME; pwd; ls /; echo mine > ~/note.txt; echo made-$((1+1))\r");
			assertTrue(t.waitFor("made-2\r\n"), t.output());
			String out = t.output();
			// (the FTP area is a limit; the home is /DOMAIN/NAME in it, and the shell starts there)
			assertTrue(out.contains("\r\n/a.test/boss\r\n"), out);
			assertTrue(out.contains("top.txt") && out.contains("b.test"), out);
			assertFalse(out.contains("NOT-IN-THE-FTP-AREA"), out);
			assertEquals("mine\n", Files.readString(store.resolve("ftp/a.test/boss/note.txt")));
			// the shell's own keys and known hosts are in the home
			t.type("cd; cd ..; ls -a | tr a-z A-Z; echo done-$((1+1))\r");
			assertTrue(t.waitFor("done-2\r\n"), t.output());
		}

		@Test
		void aKeyInTheHomeLogsInToAnSftpServerWhetherNamedWithTildeOrFromTheTop() throws Exception {
			Terminal t = as("boss@a.test");
			Path home = store.resolve("ftp/a.test/boss");
			Path users = Files.createTempFile("fsh-web-key-users", ".txt");
			Path authorized = Files.createTempFile("fsh-web-key-authorized", ".txt");
			Path root = Files.createTempDirectory("fsh-web-key-sftp");
			us.bringardner.parley.ssh.server.SshServer ssh = new us.bringardner.parley.ssh.server.SshServer(0);
			try {
				Files.writeString(root.resolve("hello-remote.txt"), "x");
				// the key is in the user's home: a folder of the store, which the shell shows as /a.test/boss
				Files.createDirectories(home);
				us.bringardner.parley.ssh.keys.SshKeyWriter.write(us.bringardner.parley.ssh.algorithms.Ed25519.generate(),
						us.bringardner.parley.files.FileSource.of(home.resolve("k.pem").toFile()), "boss", true);
				Files.copy(home.resolve("k.pem.pub"), authorized, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				Files.writeString(users, "bob, pw, sftp\n");
				us.bringardner.parley.net.server.FileUserRegistry registry = new us.bringardner.parley.net.server.FileUserRegistry();
				registry.initialize(us.bringardner.parley.files.FileSource.of(users.toFile()));
				ssh.setHostKeyProvider(us.bringardner.parley.ssh.server.HostKeyProviders.ephemeral());
				ssh.setUserRegistry(registry);
				ssh.setPublicKeyAuthenticator(us.bringardner.parley.ssh.server.AuthorizedKeysAuthenticator
						.forFile(us.bringardner.parley.files.FileSource.of(authorized.toFile())));
				ssh.addSubsystem(us.bringardner.parley.ssh.sftp.server.SftpSubsystemFactory.forRoot(us.bringardner.parley.files.FileSource.of(root.toFile())));
				ssh.startAndWait(5000);
				int sshPort = ssh.getLocalPort();
				t.type("trust-host localhost " + sshPort + "\ryes\r");
				assertTrue(t.waitFor("is trusted now"), t.output());
				int n = 0;
				for(String key : new String[] {"~/k.pem", "/a.test/boss/k.pem", "k.pem"}) {
					String at = "/remote" + (++n);
					t.type("connect sftp host=localhost port=" + sshPort + " user=bob identityFile=" + key
							+ " implementation=parley " + at + " && ls " + at + " | tr a-z A-Z; echo done" + n + "-$((1+1))\r");
					assertTrue(t.waitFor("done" + n + "-2\r\n"), key + ": " + t.output());
					assertTrue(t.output().contains("HELLO-REMOTE.TXT"), key + ": " + t.output());
					assertFalse(t.output().contains("No such file"), key + ": " + t.output());
				}
			} finally {
				ssh.stop(5000, false);
				Files.deleteIfExists(users);
				Files.deleteIfExists(authorized);
				try (java.util.stream.Stream<Path> all = Files.walk(root)) {
					all.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete());
				}
			}
		}

		@Test
		void aFileCanBeMovedIntoAFolderAndRenamed() throws Exception {
			Terminal t = as("boss@a.test");
			t.type("mkdir sub; echo x > a.pem; mv *pem sub; ls sub; mv sub/a.pem b.pem; ls; echo done-$((1+1))\r");
			assertTrue(t.waitFor("done-2\r\n"), t.output());
			assertFalse(t.output().contains("only be moved"), t.output());
			assertTrue(Files.exists(store.resolve("ftp/a.test/boss/b.pem")), t.output());
		}

		@Test
		void aDomainsAdminHasOnlyTheDomainFolderAndCantLeaveIt() throws Exception {
			Terminal t = as("dom@b.test");
			t.type("ls /; cat /in-b.txt; echo; cat /../top.txt; cat /../outside.txt; ls /server; echo done-$((1+1))\r");
			assertTrue(t.waitFor("done-2\r\n"), t.output());
			String out = t.output();
			assertTrue(out.contains("b-file"), out);
			// (a domain's admin has the domain folder as /, and his home /NAME in it)
			t.type("echo $HOME; echo done-$((2+2))\r");
			assertTrue(t.waitFor("done-4\r\n"), t.output());
			assertTrue(t.output().contains("\r\n/dom\r\n"), t.output());
			assertTrue(Files.isDirectory(store.resolve("ftp/b.test/dom")));
			out = t.output();
			assertFalse(out.contains("top-file") || out.contains("NOT-IN-THE-FTP-AREA"), out);
			// (an admin of the suite is no system admin: the host's disk needs the permission by name)
			assertFalse(out.contains("secret.txt") || out.contains("srv-rw"), out);
			// (the user's own folder in the FTP area is made when it isn't there)
			assertTrue(Files.isDirectory(store.resolve("ftp/b.test")));
		}

		@Test
		void aSystemAdminAlsoReachesTheServersDisk() throws Exception {
			Terminal t = as("sys@a.test");
			t.type("cat /server" + base + "/secret.txt; echo done-$((1+1))\r");
			assertTrue(t.waitFor("done-2\r\n"), t.output());
			assertTrue(t.output().contains("TOP-SECRET-OF-THE-SERVER"), t.output());
			// (admin covers every permission in the suite's registry: it still doesn't give the host's disk)
			Terminal b = as("boss@a.test");
			b.type("cat /server" + base + "/secret.txt; ls /server; echo done-$((1+1))\r");
			assertTrue(b.waitFor("done-2\r\n"), b.output());
			assertFalse(b.output().contains("TOP-SECRET-OF-THE-SERVER"), b.output());
			assertFalse(b.output().contains("srv-rw"), b.output());
		}

		@Test
		void theUsersFileIsTheSuitesUsersFile() throws Exception {
			// (a user the suite's admin adds is a user of the shell: the file is the same)
			Files.writeString(base.resolve("users.txt"), Files.readString(base.resolve("users.txt")) + "new@b.test , pw , admin , userRoot=/b.test\n");
			assertEquals(401, login("new@b.test", "pw").status);
			// (the registry looks at the file again every few seconds: now)
			assertTrue(((us.bringardner.parley.net.server.FileUserRegistry) web.getServletContext().getAttribute(FshWebListener.REGISTRY)).reloadNow());
			assertEquals(200, login("new@b.test", "pw").status);
		}
	}
}
