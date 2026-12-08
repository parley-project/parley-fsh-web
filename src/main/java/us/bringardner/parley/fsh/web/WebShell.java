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
	private volatile long lastActive = System.currentTimeMillis();
	private volatile boolean closed;
	private final String address;
	private final boolean wholeDisk;
	private static final System.Logger LOG = System.getLogger("us.bringardner.parley.fsh.web");

	WebShell(String user, HostedSettings settings, String address, boolean wholeDisk, Sink sink) throws IOException {
		this.user = user;
		this.address = address;
		this.wholeDisk = wholeDisk;
		this.sink = sink;
		PipeInput in = new PipeInput(typed);
		OutputStream out = new Output();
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
		c.setName("fsh-web-" + user);
		c.setDaemon(true);
	}

	String getUser() {
		return user;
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
				closed = true;
				if( wholeDisk ) {
					LOG.log(System.Logger.Level.INFO, "fsh-web: {0} from {1} ended a shell with the whole server disk", user, address);
				}
				sink.ended();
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

	boolean isClosed() {
		return closed;
	}

	/** End the shell (the browser left or it sat idle). */
	void close() {
		if( !closed ) {
			closed = true;
			Console.exit(console, 0);
			typed.close();
		}
	}

	private final class Output extends OutputStream {
		@Override
		public void write(int b) throws IOException {
			write(new byte[] { (byte) b }, 0, 1);
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			if( len > 0 && !closed ) {
				byte[] copy = new byte[len];
				System.arraycopy(b, off, copy, 0, len);
				sink.send(copy);
			}
		}
	}
}
