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
	public void aUsersHomeIsTheirDomainAndNameInTheFtpArea() throws Exception {
		MailStore s = store("parley.mail.root=" + new File(temp, "mail") + "\nparley.mail.ftp.primaryRoot=/ftp\nparley.mail.ftp.domainRoot=/ftp/{domain}\n", null);
		assertEquals(new File(temp, "mail/.ftp").getCanonicalPath(), s.ftpFolder().getCanonicalPath(), "the FTP server's default folder");
		assertEquals("/bringardner.us/tony", s.homePath("tony@Bringardner.us"));
		FileSource home = s.homeOf("tony@bringardner.us");
		assertEquals(new File(temp, "mail/.ftp/bringardner.us/tony").getCanonicalPath(), home.getCanonicalPath());
		assertTrue(home.isDirectory());
		// (the user's root only limits: the home as that root sees it)
		assertEquals("/bringardner.us/tony", MailStore.homeBelow("/", "/bringardner.us/tony"));
		assertEquals("/tony", MailStore.homeBelow("/bringardner.us/", "/bringardner.us/tony"));
		assertNull(MailStore.homeBelow("/other", "/bringardner.us/tony"));
		// (a name that is a path never leads out)
		assertEquals("/x.test/" + ShellSettings.folderName("../evil@x.test").replace("@", "@"), s.homePath("../evil@x.test").equals("/x.test/..") ? "bad" : s.homePath("../evil@x.test"));
	}

	@Test
	public void aLaterFileWinsAndTheFtpFolderComesFromTheSettings() throws Exception {
		MailStore s = store("parley.mail.root=" + new File(temp, "mail") + "\nparley.mail.ftp.root=one\nparley.iam.registry.file=/u1\n",
				"parley.mail.ftp.root=two\nparley.mail.ftp.loginPermission=admin\n");
		assertEquals(new File(temp, "mail/two").getCanonicalPath(), s.ftpFolder().getCanonicalPath());
		assertEquals("admin", s.loginPermission());
		assertEquals("/u1", s.registryFile());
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
		assertThrows(IOException.class, () -> store("parley.iam.registry.file=/x\n", null));
		assertThrows(IOException.class, () -> MailStore.read(List.of(FileSource.of(new File(temp, "none.properties")))));
	}
}
