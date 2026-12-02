package com.musicupdater.app;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Canonical containment rules for explicitly selected shared directories. No Android dependencies. */
final class SharedPathPolicy {
    private SharedPathPolicy() {}

    /**
     * A platform-provided virtual volume may resolve to another namespace. Keep the virtual
     * name for I/O, while checking the resolved target against the identity captured at selection.
     * In particular, opening a Gesher PC volume through its /mnt alias would lose its PC policy.
     */
    static File requireMappedWithin(File requested, File logicalRoot, File expectedTarget, boolean rootOnly) throws IOException {
        if (requested == null || logicalRoot == null || expectedTarget == null
                || !requested.isAbsolute() || !logicalRoot.isAbsolute() || !expectedTarget.isAbsolute())
            throw new UserMessage.Io(AppText.shared_path_policy_ioexception);
        Path lexical = requested.getAbsoluteFile().toPath();
        for (Path part : lexical) if ("..".equals(part.toString())) throw new UserMessage.Io(AppText.shared_path_policy_ioexception);
        Path root = logicalRoot.getAbsoluteFile().toPath().normalize();
        File target = expectedTarget.getAbsoluteFile();
        // Gesher's own Windows drive can resolve to guest '/'. This comparison root is
        // allowed only behind the actual PC volume name; '/' is never an I/O destination.
        boolean mappedHostRoot = isPcVolumeRoot(logicalRoot) && "/".equals(target.getPath());
        if (isProtected(requested) || isProtected(logicalRoot) || (isProtected(target) && !mappedHostRoot)
                || !lexical.normalize().startsWith(root) || (rootOnly && !lexical.normalize().equals(root)))
            throw new UserMessage.Io(AppText.shared_path_policy_ioexception_2);
        // Canonical names are comparison values only: never return/open them as an alias.
        if (!logicalRoot.getCanonicalFile().equals(target)) throw new UserMessage.Io(AppText.shared_path_policy_ioexception_3);
        File resolved = requested.getCanonicalFile();
        boolean viewingMappedRoot = mappedHostRoot && lexical.normalize().equals(root) && resolved.equals(target);
        if ((isProtected(resolved) && !viewingMappedRoot) || !resolved.toPath().startsWith(target.toPath()))
            throw new UserMessage.Io(AppText.shared_path_policy_ioexception_4);
        return lexical.normalize().toFile();
    }

    static boolean isPcVolumeRoot(File file) {
        return file != null && file.getPath().matches("/storage/PC-(?:USER|[A-Z])");
    }

    static File requireWithin(File requested, List<File> roots, boolean rootOnly) throws IOException {
        if (requested == null || !requested.isAbsolute()) throw new UserMessage.Io(AppText.shared_path_policy_ioexception);
        Path lexical = requested.getAbsoluteFile().toPath();
        for (Path part : lexical) if ("..".equals(part.toString())) throw new UserMessage.Io(AppText.shared_path_policy_ioexception);
        File canonical = requested.getCanonicalFile();
        if (isProtected(requested) || isProtected(canonical)) throw new UserMessage.Io(AppText.shared_path_policy_require_within);
        for (File root : roots) {
            File checkedRoot = root.getCanonicalFile();
            // A registered root must not silently become a link to another location.
            if (!checkedRoot.equals(root.getAbsoluteFile()) || isProtected(checkedRoot)) continue;
            boolean originalInside = lexical.normalize().startsWith(checkedRoot.toPath());
            boolean canonicalInside = canonical.toPath().startsWith(checkedRoot.toPath());
            if (originalInside && canonicalInside && (!rootOnly || canonical.equals(checkedRoot))) return canonical;
        }
        throw new UserMessage.Io(AppText.shared_path_policy_ioexception_2);
    }

    static boolean isProtected(File file) {
        String path = file.getAbsoluteFile().toPath().normalize().toString();
        if (path.equals("/") || path.equals("/mnt") || path.equals("/mnt/runtime") || path.equals("/mnt/media_rw")
                || path.equals("/mnt/user") || path.equals("/mnt/pass_through") || path.equals("/storage")
                || path.equals("/storage/emulated") || path.equals("/storage/self")) return true;
        for (String privateRoot : new String[]{"/data", "/data_mirror", "/system", "/system_ext", "/vendor", "/product",
                "/odm", "/proc", "/sys", "/dev", "/acct", "/apex", "/config", "/cache", "/metadata"}) {
            if (path.equals(privateRoot) || path.startsWith(privateRoot + "/")) return true;
        }
        String previous = "";
        for (Path part : file.getAbsoluteFile().toPath().normalize()) {
            String current = part.toString().toLowerCase(Locale.ROOT);
            if ("android".equals(previous) && ("data".equals(current) || "obb".equals(current))) return true;
            previous = current;
        }
        return false;
    }
}
