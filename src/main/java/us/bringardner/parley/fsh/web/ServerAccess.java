package us.bringardner.parley.fsh.web;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import us.bringardner.parley.iam.AuthorizationResult;
import us.bringardner.parley.iam.Requester;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.iam.permission.BasicParleyPermission;

/**
 * What of the server's disk a user may reach, as the user registry says at login. The permissions are
 * {@code shell.localdisk.all} (the whole disk, with the server process's own rights) and, for each folder
 * the deployment offers (context parameter parley.fsh.web.serverPaths), {@code shell.localdisk:PATH:rw} or
 * {@code shell.localdisk:PATH:ro}. The registry is only asked about the folders on that list: it is not
 * asked what a user holds.
 */
final class ServerAccess implements Serializable {

	private static final long serialVersionUID = 1L;

	static final String ALL = "shell.localdisk.all";
	static final String FOLDER = "shell.localdisk";

	/** a server folder a user may reach */
	static final class Folder implements Serializable {
		private static final long serialVersionUID = 1L;
		final String path;
		final boolean readOnly;

		Folder(String path, boolean readOnly) {
			this.path = path;
			this.readOnly = readOnly;
		}
	}

	static final ServerAccess NONE = new ServerAccess(false, Collections.emptyList());

	final boolean all;
	final List<Folder> folders;

	ServerAccess(boolean all, List<Folder> folders) {
		this.all = all;
		this.folders = Collections.unmodifiableList(new ArrayList<>(folders));
	}

	/** what the user who is logged in as requester may reach, of the folders offered */
	static ServerAccess of(UserRegistry registry, Requester requester, List<String> offered) {
		boolean all = allowed(registry, requester, ALL);
		List<Folder> folders = new ArrayList<>();
		for(String path : offered) {
			if( allowed(registry, requester, FOLDER+":"+path+":rw") ) {
				folders.add(new Folder(path, false));
			} else if( allowed(registry, requester, FOLDER+":"+path+":ro") ) {
				folders.add(new Folder(path, true));
			}
		}
		return new ServerAccess(all, folders);
	}

	private static boolean allowed(UserRegistry registry, Requester requester, String name) {
		AuthorizationResult r = registry.checkPermission(requester, new BasicParleyPermission(name, null), null);
		return r.getStatus() == AuthorizationResult.Status.ALLOWED;
	}
}
