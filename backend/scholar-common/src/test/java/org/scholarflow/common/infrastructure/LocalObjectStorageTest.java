package org.scholarflow.common.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectReference.Area;

class LocalObjectStorageTest {
    @TempDir Path root;

    @Test
    void sameKeyInDifferentAreasCannotCrossReadOrDelete() throws IOException {
        var source = new LocalObjectStorage(root, Area.SOURCE);
        var proof = new LocalObjectStorage(root, Area.PROOF);
        var original = source.put("batch/1", InputStream.nullInputStream(), "text/csv");
        var evidence = proof.put("batch/1", new ByteArrayInputStream(new byte[] {42}), "image/png");
        assertThatThrownBy(() -> source.open(evidence)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> source.exists(evidence)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> proof.delete(original)).isInstanceOf(AccessDeniedException.class);
        assertThat(source.exists(original)).isTrue();
        source.delete(original);
        source.delete(original);
        assertThat(source.exists(original)).isFalse();
        try (var in = proof.open(evidence)) {
            assertThat(in.readAllBytes()).containsExactly(42);
        }
    }

    @Test
    void inaccessibleDirectoryDoesNotMakeAnExistingObjectDisappear() throws IOException {
        var storage = new LocalObjectStorage(root, Area.SOURCE);
        var ref = storage.put("entry", new ByteArrayInputStream(new byte[] {42}), "text/csv");
        Path directory = root.resolve("source");
        if (OS.WINDOWS.isCurrentOs()) {
            // Windows 可以从父目录读取文件属性，测试时需同时限制目录和对象。
            Path object;
            try (var files = Files.list(directory)) {
                object = files.findFirst().orElseThrow();
            }
            try (var fileAcl = denyWindowsAccess(object);
                    var directoryAcl = denyWindowsAccess(directory)) {
                assertAccessDenied(storage, ref);
            }
        } else {
            var permissions = Files.getPosixFilePermissions(directory);
            try {
                Files.setPosixFilePermissions(directory, Set.of());
                Assumptions.assumeFalse(
                        Files.isExecutable(directory),
                        "Privileged user bypasses directory permissions");
                assertAccessDenied(storage, ref);
            } finally {
                Files.setPosixFilePermissions(directory, permissions);
            }
        }
        assertThat(storage.exists(ref)).isTrue();
        try (var in = storage.open(ref)) {
            assertThat(in.readAllBytes()).containsExactly(42);
        }
    }

    private static void assertAccessDenied(LocalObjectStorage storage, ObjectReference ref) {
        assertThatThrownBy(() -> storage.exists(ref)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> storage.delete(ref)).isInstanceOf(AccessDeniedException.class);
    }

    private static Closeable denyWindowsAccess(Path path) throws IOException {
        var view = Files.getFileAttributeView(path, AclFileAttributeView.class);
        var original = view.getAcl();
        var restricted = new ArrayList<>(original);
        var users = path.getFileSystem().getUserPrincipalLookupService();
        restricted.add(
                0,
                AclEntry.newBuilder()
                        .setType(AclEntryType.DENY)
                        .setPrincipal(users.lookupPrincipalByName(System.getProperty("user.name")))
                        .setPermissions(
                                AclEntryPermission.READ_ATTRIBUTES,
                                AclEntryPermission.READ_DATA,
                                AclEntryPermission.DELETE)
                        .build());
        view.setAcl(restricted);
        return () -> view.setAcl(original);
    }

    @Test
    void interruptedUploadLeavesNoPartialObject() throws IOException {
        var source = new LocalObjectStorage(root, Area.SOURCE);
        var broken =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("interrupted");
                    }
                };
        assertThatThrownBy(() -> source.put("batch", broken, "text/csv"))
                .isInstanceOf(IOException.class);
        assertThat(root.resolve("source")).isEmptyDirectory();
    }

    @Test
    void concurrentUploadsKeepOneCompleteVersionAndAllowIdenticalReplay() throws Exception {
        var storage = new LocalObjectStorage(root, Area.SOURCE);
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> upload(storage, barrier, (byte) 1));
            var second = executor.submit(() -> upload(storage, barrier, (byte) 2));
            assertThat(first.get()).isNotEqualTo(second.get());
            byte winner = first.get() ? (byte) 1 : (byte) 2;
            var retry =
                    storage.put("entry", new ByteArrayInputStream(new byte[] {winner}), "text/csv");
            try (var in = storage.open(retry)) {
                assertThat(in.readAllBytes()).containsExactly(winner);
            }
        }
    }

    private boolean upload(LocalObjectStorage storage, CyclicBarrier barrier, byte value)
            throws Exception {
        barrier.await();
        try {
            storage.put("entry", new ByteArrayInputStream(new byte[] {value}), "text/csv");
            return true;
        } catch (FileAlreadyExistsException expected) {
            return false;
        }
    }

    @Test
    void deleteRefusesDirectoryAtObjectPath() throws IOException {
        var storage = new LocalObjectStorage(root, Area.SOURCE);
        var ref = storage.put("entry", InputStream.nullInputStream(), "text/csv");
        Path target;
        try (var files = Files.list(root.resolve("source"))) {
            target = files.findFirst().orElseThrow();
        }
        Files.delete(target);
        Files.createDirectory(target);
        assertThatThrownBy(() -> storage.exists(ref)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> storage.delete(ref)).isInstanceOf(AccessDeniedException.class);
        assertThat(target).isEmptyDirectory();
    }

    @Test
    void refusesLinkedStorageArea() throws IOException {
        var storage = new LocalObjectStorage(root, Area.SOURCE);
        Path source = root.resolve("source");
        Files.delete(source);
        Path proof = Files.createDirectory(root.resolve("proof"));
        try {
            Files.createSymbolicLink(source, proof);
        } catch (FileSystemException failure) {
            if (!OS.WINDOWS.isCurrentOs()) {
                throw failure;
            }
            Assumptions.abort("Windows cannot create the test symlink: " + failure.getReason());
        }
        assertThatThrownBy(() -> storage.exists(new ObjectReference(Area.SOURCE, "entry")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> new LocalObjectStorage(root, Area.SOURCE))
                .isInstanceOf(AccessDeniedException.class);
    }
}
