package us.bringardner.parley.fsh.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.files.FileSource;

/** The mail suite's store as the shell finds it. */
public class TestMailStore {

	@TempDir
	File temp;

	private MailStore store(String first, String second) throws Exception {
		Files.writeString(new File(temp, "a.properties").toPath(), first);
		List<FileSource> files = new java.util.ArrayList<>();
		files.add(FileSource.of(new File(temp, "a.properties")));
		if( second != null ) {
			Files.writeString(new File(temp, "b.properties").toPath(), second);
			files.add(FileSource.of(new File(temp, "b.properties")));
		}
		files.add(FileSource.of(new File(temp, "missing.properties")));
		return MailStore.read(files);
	}

	@Test
	public void theFtpAreaAndThePrivateAreasAreApartInTheStore() throws Exception {
		MailStore s = store("parley.mail.root=" + new File(temp, "mail") + "\n", null);
		FileSource ftp = s.ftpFolder();
		assertEquals(new File(temp, "mail/.ftp").getCanonicalPath(), ftp.getCanonicalPath(), "the FTP server's default folder");
		FileSource mine = s.privateOf("ann@a.test");
		assertEquals(new File(temp, "mail/.fsh/ann%40a%2Etest").getCanonicalPath(), mine.getCanonicalPath());
		assertTrue(mine.isDirectory());
		assertFalse(mine.getCanonicalPath().startsWith(ftp.getCanonicalPath() + File.separator));
	}

	@Test
	public void aLaterFileWinsAndTheFtpFolderComesFromTheSettings() throws Exception {
		MailStore s = store("parley.mail.root=" + new File(temp, "mail") + "\nparley.mail.ftp.root=one\nparley.mail.users=/u1\n",
				"parley.mail.ftp.root=two\nparley.mail.ftp.loginPermission=admin\n");
		assertEquals(new File(temp, "mail/two").getCanonicalPath(), s.ftpFolder().getCanonicalPath());
		assertEquals("admin", s.loginPermission());
		assertEquals("/u1", s.usersFile());
	}

	@Test
	public void aSystemPropertyWinsOverTheFiles() throws Exception {
		MailStore s = store("parley.mail.root=" + new File(temp, "mail") + "\n", null);
		System.setProperty(MailStore.FTP_ROOT, "from-property");
		try {
			assertEquals(new File(temp, "mail/from-property").getCanonicalPath(), s.ftpFolder().getCanonicalPath());
		} finally {
			System.clearProperty(MailStore.FTP_ROOT);
		}
	}

	@Test
	public void aUsersFolderIsAlwaysInsideTheFtpArea() throws Exception {
		MailStore s = store("parley.mail.root=" + new File(temp, "mail") + "\n", null);
		FileSource ftp = s.ftpFolder();
		assertEquals(ftp.getCanonicalPath(), s.filesOf("/").getCanonicalPath());
		assertEquals(new File(ftp.getCanonicalPath(), "b.test").getPath(), s.filesOf("/b.test/").getCanonicalPath());
		assertTrue(MailStore.usableRoot("/b.test"));
		assertFalse(MailStore.usableRoot("/../x"));
		assertFalse(MailStore.usableRoot("/a/./b"));
		assertNull(MailStore.child(ftp, "/b/../.."));
		assertThrows(IOException.class, () -> s.filesOf("../x"));
	}

	@Test
	public void settingsThatNameNoStoreOrNoFileAreRefused() throws Exception {
		assertThrows(IOException.class, () -> store("parley.mail.users=/x\n", null));
		assertThrows(IOException.class, () -> MailStore.read(List.of(FileSource.of(new File(temp, "none.properties")))));
	}
}
