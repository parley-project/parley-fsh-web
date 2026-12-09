package us.bringardner.parley.fsh.web;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** The page uses the Parley look from parley-brand: its files come with the war, and the page asks for them. */
public class TestLookPage {

	private static String page(String name) throws IOException {
		return Files.readString(Path.of("src/main/webapp", name), StandardCharsets.UTF_8);
	}

	@Test
	public void theBrandJarBringsTheLookFilesAndThemes() {
		for (String file : new String[] { "look.js", "look.css", "themes/themes.list", "themes/Gold.theme", "themes/Dark.theme" }) {
			assertNotNull(getClass().getResource("/META-INF/resources/parley-look/" + file), file);
		}
	}

	@Test
	public void thePageLoadsTheLookAndHasItsButtons() throws IOException {
		String html = page("index.html");
		assertTrue(html.contains("href=\"parley-look/look.css\""));
		assertTrue(html.contains("src=\"parley-look/look.js\""));
		assertTrue(html.contains("id=\"look\""), "the top bar's button");
		assertTrue(html.contains("id=\"loginLook\""), "the login page's button");
		// (the look.js is loaded before app.js, which calls it)
		assertTrue(html.indexOf("parley-look/look.js") < html.indexOf("src=\"app.js\""));
	}

	@Test
	public void theLookFilesAreAllowedByThePagesPolicy() throws IOException {
		// look.js sets colours through the style object and loads only files of the page's own origin
		String html = page("index.html");
		assertTrue(html.contains("default-src 'self'"));
		assertTrue(!html.contains("<script>"), "no inline script");
	}

	@Test
	public void theTerminalFollowsTheTheme() throws IOException {
		String js = page("app.js");
		assertTrue(js.contains("term.options.theme"));
		assertTrue(js.contains("ParleyLook") && js.contains(".init({"));
		assertTrue(js.contains("key: 'fontSize'"));
		assertTrue(js.contains("key: 'fontFamily'"));
		assertTrue(js.contains("key: 'timeout'"));
		assertTrue(js.contains("key: 'keyBar'"));
		assertTrue(page("index.html").contains("id=\"keybar\""));
	}
}
