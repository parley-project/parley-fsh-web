package us.bringardner.parley.fsh.web;

import java.io.IOException;
import java.io.OutputStream;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.ConsoleSignal;
import us.bringardner.fsh.HostedSettings;
import us.bringardner.fsh.exec.PipeInput;
import us.bringardner.fsh.ssh.SshTerminal;

/**
 * One browser's shell: a hosted fsh {@link Console} (no local disk, no programs of the server)
 * reading the bytes the browser typed and writing what the terminal shows.
 *
 * @author Tony Bringardner
 */
final class WebShell {

	/** where the shell's output goes (the WebSocket) */
	interface Sink {
		void send(byte[] data) throws IOException;

		/** the shell ended */
		void ended();
	}

	private static final int CTRL_C = 3;

	private final String user;
	private final ByteQueueInput typed = new ByteQueueInput();
	private final Console console;
	private final SshTerminal term;
	private final Sink sink;
	private final Output output = new Output();
	private volatile long lastActive = System.currentTimeMillis();
	/** how long it may sit idle (no keys) before it is closed; set when it is added to the registry */
	private volatile long idleMs;
	private volatile boolean closed;
	/** the web app is stopping: the socket is not told (its classes are gone; the container closes it) */
	private volatile boolean quiet;
	/** the browser's terminal is behind: the shell's output waits (see flow) */
	private volatile boolean paused;
	private final String address;
	private final boolean wholeDisk;
	private static final System.Logger LOG = System.getLogger("us.bringardner.parley.fsh.web");

	WebShell(String user, HostedSettings settings, String address, boolean wholeDisk, Sink sink) throws IOException {
		this.user = user;
		this.address = address;
		this.wholeDisk = wholeDisk;
		this.sink = sink;
		PipeInput in = new PipeInput(typed);
		OutputStream out = output;
		term = new SshTerminal(in, out, out, true);
		Console c = Console.hosted(settings);
		console = c;
		c.setKeyboardReader(term);
		c.setStdIn(in);
		c.setStdOut(term.getStdOut());
		c.setStdErr(term.getStdErr());
		c.execute("-i");
		// (the server's own user is not the user: no # in the prompt)
		c.setVariable("PS1", "\\u@\\h:\\w$ ");
		// (~/.fshrc of the user's own folder)
		c.runHostedStartup();
		c.setName("fsh-web-" + user);
		c.setDaemon(true);
	}

	String getUser() {
		return user;
	}

	long getIdleMs() {
		return idleMs;
	}

	void setIdleMs(long idleMs) {
		this.idleMs = idleMs;
	}

	long getLastActive() {
		return lastActive;
	}

	/** Start reading commands; the sink is told when the shell ends. */
	void start() {
		if( wholeDisk ) {
			LOG.log(System.Logger.Level.INFO, "fsh-web: {0} from {1} started a shell with the whole server disk", user, address);
		}
		Thread watcher = new Thread(() -> {
			try {
				console.start();
				while( console.isAlive() ) {
					console.join(500);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				// (what the shell wrote last, such as "logout", still goes to the browser)
				output.drain();
				closed = true;
				if( wholeDisk ) {
					LOG.log(System.Logger.Level.INFO, "fsh-web: {0} from {1} ended a shell with the whole server disk", user, address);
				}
				if( !quiet ) {
					sink.ended();
				}
			}
		}, "fsh-web-watch-" + user);
		watcher.setDaemon(true);
		watcher.start();
	}

	/** Keys from the browser. Ctrl-C while a command runs interrupts it; at the prompt the terminal handles it. */
	void input(byte[] data) {
		if( closed ) {
			return;
		}
		lastActive = System.currentTimeMillis();
		int from = 0;
		for(int i = 0; i < data.length; i++) {
			// (while a full-screen program is up, Ctrl-C is its key)
			if( data[i] == CTRL_C && console.state == Console.ConsoleState.Executing && !term.getSessionTerminal().isScreenUp() ) {
				typed.feed(data, from, i - from);
				from = i + 1;
				console.handleSignal(ConsoleSignal.Interupt);
			}
		}
		typed.feed(data, from, data.length - from);
	}

	/** The terminal's size changed. */
	void resize(int columns, int rows) {
		if( columns > 0 && columns < 1000 && rows > 0 && rows < 1000 ) {
			console.setVariable("COLUMNS", Integer.toString(columns));
			console.setVariable("LINES", Integer.toString(rows));
			term.getSessionTerminal().setSize(columns, rows);
		}
	}

	/**
	 * The browser's terminal draws more slowly than a command can write (ls -lR / froze the page).
	 * It says when it is behind (pause) and when it has caught up; a command that writes meanwhile waits.
	 */
	void flow(boolean resume) {
		paused = !resume;
		if( resume ) {
			synchronized (output) {
				output.notifyAll();
			}
		}
	}

	boolean isClosed() {
		return closed;
	}

	/** End the shell because the web app is stopping. */
	void closeForShutdown() {
		quiet = true;
		close();
	}

	/** End the shell (the browser left or it sat idle). */
	void close() {
		if( !closed ) {
			closed = true;
			Console.exit(console, 0);
			typed.close();
		}
	}

	/** one thread sends what the shells' outputs have collected */
	private static final java.util.concurrent.ScheduledExecutorService SENDER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "fsh-web-output");
		t.setDaemon(true);
		return t;
	});
	private static final int COLLECT_MS = 3;
	private static final int COLLECT_MAX = 16 * 1024;

	/**
	 * The shell's output, sent in few messages: the terminal writes a character at a time, and a
	 * WebSocket message (and TLS record) for each is slow over a real network (a pasted line showed
	 * only a few characters per key). What is written is collected for a few milliseconds and sent as
	 * one message.
	 */
	private final class Output extends OutputStream {
		private final java.io.ByteArrayOutputStream pending = new java.io.ByteArrayOutputStream();
		private boolean scheduled;

		@Override
		public void write(int b) throws IOException {
			write(new byte[] { (byte) b }, 0, 1);
		}

		@Override
		public synchronized void write(byte[] b, int off, int len) throws IOException {
			if( len <= 0 || closed ) {
				return;
			}
			pending.write(b, off, len);
			while( paused && !closed ) {
				try {
					// (releases the lock: what is collected is still sent, a resume or a close ends the wait)
					wait(200);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new java.io.InterruptedIOException("interrupted while the terminal was behind");
				}
			}
			if( pending.size() >= COLLECT_MAX ) {
				sendPending();
			} else if( !scheduled ) {
				scheduled = true;
				SENDER.schedule(this::timed, COLLECT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
			}
		}

		private void timed() {
			try {
				sendPending();
			} catch (IOException e) {
				// the browser is gone: the socket's close ends the shell
			}
		}

		/** (the terminal flushes after every character: that is what is collected, so a flush waits for the timer) */
		@Override
		public void flush() {
			// sent by the timer, a few milliseconds later
		}

		private void drain() {
			try {
				sendPending();
			} catch (IOException e) {
				// the browser is gone
			}
		}

		private synchronized void sendPending() throws IOException {
			scheduled = false;
			if( pending.size() > 0 && !closed ) {
				byte[] data = pending.toByteArray();
				pending.reset();
				sink.send(data);
			}
		}
	}
}
