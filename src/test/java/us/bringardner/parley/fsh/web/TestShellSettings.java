package us.bringardner.parley.fsh.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.fsh.HostedSettings;
import us.bringardner.parley.files.FileSource;

/** What a user's shell is made of: their folder, its size limit, the server folders. */
public class TestShellSettings {

	@TempDir
	File temp;

	@Test
	public void theUserFolderHasTheSizeLimit() throws Exception {
		ShellSettings s = new ShellSettings(FileSource.of(new File(temp, "home")), 100);
		HostedSettings h = s.settings("ann", ServerAccess.NONE);
		assertTrue(h.mounts().isEmpty());
		FileSource f = h.root().getChild("big.bin");
		try (OutputStream out = f.getOutputStream()) {
			out.write(new byte[80]);
		}
		assertThrows(IOException.class, () -> {
			try (OutputStream out = h.root().getChild("more.bin").getOutputStream()) {
				out.write(new byte[80]);
			}
		});
		assertEquals(80, new File(temp, "home/ann/big.bin").length());
	}

	@Test
	public void serverFoldersAreMountedByName() throws Exception {
		File a = new File(temp, "a/data");
		File b = new File(temp, "b/data");
		assertTrue(a.mkdirs());
		assertTrue(b.mkdirs());
		ServerAccess access = new ServerAccess(false, java.util.List.of(
				new ServerAccess.Folder(a.getPath(), false), new ServerAccess.Folder(b.getPath(), true),
				new ServerAccess.Folder(new File(temp, "missing").getPath(), true)));
		HostedSettings h = new ShellSettings(FileSource.of(new File(temp, "home")), 0).settings("ann", access);
		assertEquals(java.util.List.of("server-data", "server-data-2"), new java.util.ArrayList<>(h.mounts().keySet()));
	}
}
