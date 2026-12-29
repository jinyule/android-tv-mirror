package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;

import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;
import com.jinyule.mirror.sender.adb.AdbKeyStore.WrappedKeyFile;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Path;
import java.security.KeyStoreException;
import java.util.ArrayList;
import java.util.List;

/** 只有合成的文件状态、配对标记和包装密钥操作，不连接 Keystore。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbLocalClearTest {
    private static final class FakeFile extends File {
        boolean success, present;
        int attempts;

        FakeFile() { super("synthetic"); }

        @Override public boolean delete() { attempts++; return success; }
        @Override public boolean exists() { return present; }
        @Override public Path toPath() { throw new AssertionError("不能访问磁盘"); }
    }

    @Test public void deleteFailureIsNotAbsenceAndUnknownIsNotSuccess() {
        FakeFile file = new FakeFile();
        WrappedKeyFile store = new WrappedKeyFile(file, () -> { throw new AssertionError(); });
        file.present = true;
        assertEquals(ClearResult.FAILED, new AdbIdentitySource(store, "mock").forget());
        assertEquals(1, file.attempts);
        file.present = false;
        assertEquals(ClearResult.ABSENT, WrappedKeyFile.clearFile(file, () -> true));
        assertEquals(ClearResult.UNKNOWN, WrappedKeyFile.clearFile(file, () -> false));
        assertEquals(ClearResult.UNKNOWN, WrappedKeyFile.clearFile(file, () -> { throw new SecurityException(); }));
        file.success = true;
        assertEquals(ClearResult.CLEARED, store.clear());
        assertEquals(5, file.attempts);
    }

    private final List<String> order = new ArrayList<>();

    private AdbKeyStore store(java.util.function.Supplier<ClearResult> remove) {
        return new AdbKeyStore() {
            @Override public byte[] read() { throw new AssertionError(); }
            @Override public void write(byte[] bytes) { throw new AssertionError(); }
            @Override public ClearResult clear() { return remove.get(); }
        };
    }

    @Test public void markerFailureDoesNotSkipFileOrAlias() {
        AdbKeyStore file = store(() -> {
            order.add("file");
            return ClearResult.ABSENT;
        });
        AdbKeyStore keys = store(() -> AndroidAdb.clearKeys(file, () -> {
            order.add("alias");
            return ClearResult.CLEARED;
        }));
        AdbIdentitySource identity = new AdbIdentitySource(keys, "mock");
        assertEquals(ClearResult.FAILED, identity.forget(() -> {
            order.add("marker");
            return false;
        }));
        assertEquals(List.of("marker", "file", "alias"), order);
        assertEquals(ClearResult.CLEARED, identity.forget(() -> true));
    }

    @Test public void aliasExceptionCannotHideAnEarlierFailure() {
        AndroidAdb.ClearAlias unavailable = () -> {
            order.add("alias");
            throw new KeyStoreException("mock");
        };
        assertEquals(ClearResult.UNKNOWN, AndroidAdb.clearKeys(store(() -> ClearResult.CLEARED), unavailable));
        assertEquals(ClearResult.FAILED, AndroidAdb.clearKeys(store(() -> ClearResult.FAILED), unavailable));
        assertEquals(ClearResult.UNKNOWN, AndroidAdb.clearKeys(store(() -> { throw new SecurityException(); }), unavailable));
        assertEquals(List.of("alias", "alias", "alias"), order);
        assertEquals(ClearResult.FAILED, AndroidAdb.clearKeys(store(() -> ClearResult.ABSENT), () -> ClearResult.FAILED));
        assertEquals(ClearResult.ABSENT, AndroidAdb.clearKeys(store(() -> ClearResult.ABSENT), () -> ClearResult.ABSENT));
    }
}
