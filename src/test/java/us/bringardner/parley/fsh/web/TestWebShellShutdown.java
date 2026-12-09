package us.bringardner.parley.fsh.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.files.FileSource;

/** When the web app stops its shells end without telling the sockets (their classes are gone then). */
public class TestWebShellShutdown {

	@TempDir
	File temp;

	private static final class Sink implements WebShell.Sink {
		final AtomicInteger ended = new AtomicInteger();
		final CountDownLatch gone = new CountDownLatch(1);

		@Override
		public void send(byte[] data) throws IOException {
		}

		@Override
		public void ended() {
			ended.incrementAndGet();
			gone.countDown();
		}
	}

	private WebShell start(Sink sink) throws Exception {
		ShellSettings s = new ShellSettings(FileSource.of(new File(temp, "home")), 100);
		WebShell shell = new WebShell("ann", s.settings("ann", ServerAccess.NONE), "test", false, sink);
		shell.start();
		return shell;
	}

	@Test
	public void aShellClosedForShutdownDoesNotTellTheSocket() throws Exception {
		Sink sink = new Sink();
		WebShell shell = start(sink);
		shell.closeForShutdown();
		Thread.sleep(1500);
		assertEquals(0, sink.ended.get());
		assertTrue(shell.isClosed());
	}

	@Test
	public void aShellClosedAtAnyOtherTimeTellsTheSocket() throws Exception {
		Sink sink = new Sink();
		WebShell shell = start(sink);
		shell.close();
		assertTrue(sink.gone.await(10, TimeUnit.SECONDS));
		assertEquals(1, sink.ended.get());
	}
}
