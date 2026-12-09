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

	WebShells(int max, int idleMinutes) {
		this.max = max;
		this.idleMs = TimeUnit.MINUTES.toMillis(Math.max(1, idleMinutes));
		timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "fsh-web-idle");
			t.setDaemon(true);
			return t;
		});
		timer.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
	}

	synchronized boolean add(String httpSessionId, WebShell shell) {
		sweep();
		if( shells.size() >= max ) {
			return false;
		}
		shells.add(new Entry(httpSessionId, shell));
		return true;
	}

	void remove(WebShell shell) {
		shells.removeIf(e -> e.shell == shell);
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
			} else if( now - e.shell.getLastActive() > idleMs ) {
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
