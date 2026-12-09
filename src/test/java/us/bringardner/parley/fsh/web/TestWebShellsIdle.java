package us.bringardner.parley.fsh.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.files.FileSource;

/** How long a shell may sit idle: the user's choice, within the server's most, shell by shell. */
public class TestWebShellsIdle {

	@TempDir
	File temp;

	private final WebShells shells = new WebShells(10, 30, 480);

	@AfterEach
	public void stop() {
		shells.shutdown();
	}

	private static final class Sink implements WebShell.Sink {
		final CountDownLatch gone = new CountDownLatch(1);

		@Override
		public void send(byte[] data) throws IOException {
		}

		@Override
		public void ended() {
			gone.countDown();
		}
	}

	private WebShell shell(String user, Sink sink) throws Exception {
		ShellSettings s = new ShellSettings(FileSource.of(new File(temp, "home")), 100);
		WebShell shell = new WebShell(user, s.settings(user, ServerAccess.NONE), "test", false, sink);
		shell.start();
		return shell;
	}

	@Test
	public void aChoiceIsAtLeastAMinuteAndAtMostTheServersMost() {
		assertEquals(30, shells.idleMinutes());
		assertEquals(480, shells.maxIdleMinutes());
		assertEquals(60_000L, shells.idleFor(0));
		assertEquals(60_000L, shells.idleFor(-5));
		assertEquals(15 * 60_000L, shells.idleFor(15));
		assertEquals(480 * 60_000L, shells.idleFor(480));
		assertEquals(480 * 60_000L, shells.idleFor(100_000));
	}

	@Test
	public void theServersMostIsNeverLessThanItsDefault() {
		WebShells odd = new WebShells(10, 60, 10);
		try {
			assertEquals(60, odd.maxIdleMinutes());
		} finally {
			odd.shutdown();
		}
	}

	@Test
	public void aShellWithoutAChoiceHasTheServersIdleTime() throws Exception {
		WebShell s = shell("ann", new Sink());
		assertTrue(shells.add("a", s));
		assertEquals(30 * 60_000L, s.getIdleMs());
	}

	@Test
	public void eachShellIsClosedAfterItsOwnIdleTime() throws Exception {
		Sink shortSink = new Sink(), longSink = new Sink();
		WebShell shortOne = shell("ann", shortSink), longOne = shell("bob", longSink);
		assertTrue(shells.add("a", shortOne));
		assertTrue(shells.add("b", longOne));
		shortOne.setIdleMs(20);
		longOne.setIdleMs(60_000L);
		Thread.sleep(100);
		// (a shell added later sweeps the idle ones)
		WebShell third = shell("cy", new Sink());
		assertTrue(shells.add("c", third));
		assertTrue(shortSink.gone.await(10, TimeUnit.SECONDS), "the short one ended");
		assertTrue(shortOne.isClosed());
		assertFalse(longOne.isClosed(), "the long one is still open");
		assertFalse(third.isClosed());
	}
}
