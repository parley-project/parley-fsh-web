package us.bringardner.parley.fsh.web;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The bytes a browser typed, as a stream the shell reads: blocks until some arrive, and ends
 * (-1) once {@link #close()} was called and what was queued is read.
 *
 * @author Tony Bringardner
 */
final class ByteQueueInput extends InputStream {

	private static final byte[] END = new byte[0];

	private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
	private byte[] current = END;
	private int pos;
	private boolean ended;

	void feed(byte[] data, int off, int len) {
		if( len > 0 ) {
			byte[] copy = new byte[len];
			System.arraycopy(data, off, copy, 0, len);
			queue.add(copy);
		}
	}

	@Override
	public void close() {
		queue.add(END);
	}

	private boolean fill() throws IOException {
		while( pos >= current.length ) {
			if( ended ) {
				return false;
			}
			try {
				current = queue.take();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new java.io.InterruptedIOException();
			}
			pos = 0;
			if( current == END ) {
				ended = true;
				return false;
			}
		}
		return true;
	}

	@Override
	public int read() throws IOException {
		return fill() ? current[pos++] & 0xff : -1;
	}

	@Override
	public int read(byte[] b, int off, int len) throws IOException {
		if( len == 0 ) {
			return 0;
		}
		if( !fill() ) {
			return -1;
		}
		int n = Math.min(len, current.length - pos);
		System.arraycopy(current, pos, b, off, n);
		pos += n;
		return n;
	}

	@Override
	public int available() {
		return Math.max(0, current.length - pos);
	}
}
