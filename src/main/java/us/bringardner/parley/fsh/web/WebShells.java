package us.bringardner.parley.fsh.web;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The open shells: a limit on how many, and the idle ones closed.
 *
 * @author Tony Bringardner
 */
final class WebShells {

	private final int max;
	private final long idleMs;
	private final List<Entry> shells = new CopyOnWriteArrayList<>();
	private final ScheduledExecutorService timer;

	private static final class Entry {
		final String httpSessionId;
		final WebShell shell;

		Entry(String httpSessionId, WebShell shell) {
			this.httpSessionId = httpSessionId;
			this.shell = shell;
		}
	}

	private final long maxIdleMs;

	WebShells(int max, int idleMinutes) {
		this(max, idleMinutes, DEFAULT_MAX_IDLE_MINUTES);
	}

	/**
	 * @param idleMinutes how long a shell may sit idle when its user has not chosen (a user's choice is idleFor)
	 * @param maxIdleMinutes the most a user may choose; never less than idleMinutes
	 */
	WebShells(int max, int idleMinutes, int maxIdleMinutes) {
		this.max = max;
		this.idleMs = TimeUnit.MINUTES.toMillis(Math.max(1, idleMinutes));
		this.maxIdleMs = Math.max(this.idleMs, TimeUnit.MINUTES.toMillis(maxIdleMinutes));
		timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "fsh-web-idle");
			t.setDaemon(true);
			return t;
		});
		timer.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
	}

	static final int DEFAULT_MAX_IDLE_MINUTES = 480;

	/** minutes a shell sits idle when its user has not chosen */
	int idleMinutes() {
		return (int) TimeUnit.MILLISECONDS.toMinutes(idleMs);
	}

	/** the most minutes a user may choose */
	int maxIdleMinutes() {
		return (int) TimeUnit.MILLISECONDS.toMinutes(maxIdleMs);
	}

	/** The idle time for a user's choice (minutes): at least a minute and at most what the server allows. */
	long idleFor(int minutes) {
		return Math.min(maxIdleMs, Math.max(TimeUnit.MINUTES.toMillis(1), TimeUnit.MINUTES.toMillis(minutes)));
	}

	synchronized boolean add(String httpSessionId, WebShell shell) {
		sweep();
		if( shells.size() >= max ) {
			return false;
		}
		if( shell.getIdleMs() <= 0 ) {
			shell.setIdleMs(idleMs);
		}
		shells.add(new Entry(httpSessionId, shell));
		return true;
	}

	void remove(WebShell shell) {
		shells.removeIf(e -> e.shell == shell);
	}

	/** the open shells, for tests */
	java.util.List<WebShell> shells() {
		java.util.List<WebShell> list = new ArrayList<>();
		for(Entry e : shells) {
			list.add(e.shell);
		}
		return list;
	}

	int size() {
		return shells.size();
	}

	/** The login ended: its shells end with it. */
	void closeSession(String httpSessionId) {
		for(Entry e : new ArrayList<>(shells)) {
			if( e.httpSessionId.equals(httpSessionId) ) {
				e.shell.close();
				shells.remove(e);
			}
		}
	}

	private void sweep() {
		long now = System.currentTimeMillis();
		for(Entry e : new ArrayList<>(shells)) {
			if( e.shell.isClosed() ) {
				shells.remove(e);
			} else if( now - e.shell.getLastActive() > e.shell.getIdleMs() ) {
				e.shell.close();
				shells.remove(e);
			}
		}
	}

	void shutdown() {
		timer.shutdownNow();
		for(Entry e : new ArrayList<>(shells)) {
			e.shell.closeForShutdown();
		}
		shells.clear();
	}
}
