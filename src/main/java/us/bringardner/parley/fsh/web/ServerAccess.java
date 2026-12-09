package us.bringardner.parley.fsh.web;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import us.bringardner.parley.iam.ParleyPermission;
import us.bringardner.parley.iam.ParleyPrincipal;
import us.bringardner.parley.iam.PermissionManager;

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
	/** the user's folder in the FTP area (the registry's userRoot), when the shell's files are the mail store's; else null */
	final String userRoot;

	ServerAccess(boolean all, List<Folder> folders) {
		this(all, folders, null);
	}

	ServerAccess(boolean all, List<Folder> folders, String userRoot) {
		this.all = all;
		this.folders = Collections.unmodifiableList(new ArrayList<>(folders));
		this.userRoot = userRoot;
	}

	/** the same access, with the user's folder in the FTP area */
	ServerAccess withUserRoot(String root) {
		return new ServerAccess(all, folders, root);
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

	/**
	 * What the user may reach when only a permission the user was <em>given</em> counts (the mail suite's registry):
	 * there {@code admin} covers every permission, so asking the registry would hand the server's disk to every
	 * administrator. The host's disk is for a system administrator who was granted it by name.
	 */
	static ServerAccess ofGranted(UserRegistry registry, ParleyPrincipal user, List<String> offered) {
		java.util.Set<String> given = new java.util.HashSet<>();
		if( registry instanceof PermissionManager ) {
			try {
				for(ParleyPermission p : ((PermissionManager) registry).findGrants(user)) {
					if( p.getResourceId() == null ) {
						given.add(p.getName());
					}
				}
			} catch (Exception e) {
				// (the registry can't say now: no access to the disk)
				given.clear();
			}
		}
		List<Folder> folders = new ArrayList<>();
		for(String path : offered) {
			if( given.contains(FOLDER+":"+path+":rw") ) {
				folders.add(new Folder(path, false));
			} else if( given.contains(FOLDER+":"+path+":ro") ) {
				folders.add(new Folder(path, true));
			}
		}
		return new ServerAccess(given.contains(ALL), folders);
	}

	private static boolean allowed(UserRegistry registry, Requester requester, String name) {
		AuthorizationResult r = registry.checkPermission(requester, new BasicParleyPermission(name, null), null);
		return r.getStatus() == AuthorizationResult.Status.ALLOWED;
	}
}
