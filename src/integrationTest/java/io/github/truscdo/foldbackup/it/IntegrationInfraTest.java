package io.github.truscdo.foldbackup.it;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-JVM tests for integration-test infrastructure helpers (no Minecraft server startup).
 */
class IntegrationInfraTest {

    @Test
    void jvmTuningArgsIncludeDefaultsAndPrecedence() {
        List<String> defaults = ServerProcessManager.buildServerJvmTuningArgs(null, null, null, null);
        assertEquals(List.of("-Xmx1536m"), defaults);

        List<String> fromEnv = ServerProcessManager.buildServerJvmTuningArgs("  ", "2G", null, "3");
        assertEquals(List.of("-Xmx2G", "-XX:ActiveProcessorCount=3"), fromEnv);

        List<String> propOverridesEnv = ServerProcessManager.buildServerJvmTuningArgs(
                "-Xmx1024M", "4G", "2", "8");
        assertEquals(List.of("-Xmx1024M", "-XX:ActiveProcessorCount=2"), propOverridesEnv);
    }

    @Test
    void jvmTuningArgsRejectInvalidValues() {
        assertThrows(IllegalArgumentException.class,
                () -> ServerProcessManager.buildServerJvmTuningArgs("invalid", null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> ServerProcessManager.buildServerJvmTuningArgs(null, null, "0", null));
        assertThrows(IllegalArgumentException.class,
                () -> ServerProcessManager.buildServerJvmTuningArgs(null, null, "-2", null));
        assertThrows(IllegalArgumentException.class,
                () -> ServerProcessManager.buildServerJvmTuningArgs(null, null, "abc", null));
    }

    @Test
    void rconConnectClosesSocketOnAuthFailure() throws Exception {
        CountDownLatch clientDisconnected = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread worker = new Thread(() -> {
                try (Socket client = server.accept()) {
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    DataOutputStream out = new DataOutputStream(client.getOutputStream());
                    readPacket(in);
                    writePacket(out, -1, 2, "");
                    if (in.read() == -1) {
                        clientDisconnected.countDown();
                    }
                } catch (IOException ignored) {
                    clientDisconnected.countDown();
                }
            });
            worker.setDaemon(true);
            worker.start();

            try (RconClient rcon = new RconClient("127.0.0.1", server.getLocalPort(), "wrong")) {
                IOException ex = assertThrows(IOException.class, rcon::connect);
                assertTrue(ex.getMessage().contains("auth failed"));
                assertTrue(clientDisconnected.await(3, TimeUnit.SECONDS),
                        "RconClient.connect() should close socket immediately on auth failure");
            }
        }
    }

    @Test
    void rconSendCommandHandlesStopCaseInsensitivelyWithoutDelimiter() throws Exception {
        AtomicInteger commandsReceived = new AtomicInteger();
        for (String stopCmd : List.of("stop", "/stop", " /STOP ", "Stop")) {
            commandsReceived.set(0);
            try (ServerSocket singleServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                Thread t = new Thread(() -> {
                    try (Socket client = singleServer.accept()) {
                        DataInputStream in = new DataInputStream(client.getInputStream());
                        DataOutputStream out = new DataOutputStream(client.getOutputStream());
                        RawPacket login = readPacket(in);
                        writePacket(out, login.id(), 2, "");
                        RawPacket cmd = readPacket(in);
                        commandsReceived.incrementAndGet();
                        writePacket(out, cmd.id(), 0, "Stopping the server");
                    } catch (IOException ignored) {
                    }
                });
                t.setDaemon(true);
                t.start();

                try (RconClient rcon = new RconClient("127.0.0.1", singleServer.getLocalPort(), "pw")) {
                    rcon.connect();
                    String resp = rcon.sendCommand(stopCmd);
                    assertEquals("Stopping the server", resp);
                }
                t.join(3000);
                assertEquals(1, commandsReceived.get(),
                        "Expected no delimiter packet for stop command: " + stopCmd);
            }
        }
    }

    @Test
    void rconSendCommandThrowsWhenDisconnectedDuringDelimiterWait() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread worker = new Thread(() -> {
                try (Socket client = server.accept()) {
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    DataOutputStream out = new DataOutputStream(client.getOutputStream());
                    RawPacket login = readPacket(in);
                    writePacket(out, login.id(), 2, "");
                    RawPacket cmd = readPacket(in);
                    writePacket(out, cmd.id(), 0, "partial-response");
                    readPacket(in); // receive sentinel packet, then close without replying
                } catch (IOException ignored) {
                }
            });
            worker.setDaemon(true);
            worker.start();

            try (RconClient rcon = new RconClient("127.0.0.1", server.getLocalPort(), "pw")) {
                rcon.connect();
                IOException ex = assertThrows(IOException.class, () -> rcon.sendCommand("/foldbackup list"));
                assertTrue(ex.getMessage().contains("delimiter"), ex.getMessage());
            }
        }
    }

    @Test
    void archiveLogsDirectoryCopiesRegularFilesWithoutOverwritingDistinctTargets(@TempDir Path tempDir)
            throws IOException {
        Path logsDir = tempDir.resolve("logs");
        Files.createDirectories(logsDir);
        assertFalse(SharedServerExtension.SharedServerHandle.archiveLogsDirectory(
                logsDir, tempDir.resolve("empty-target")));

        Files.writeString(logsDir.resolve("latest.log"), "first run");
        Files.createDirectories(logsDir.resolve("nested"));

        Path firstArchive = tempDir.resolve("artifacts/shared-server-before-restart-1");
        assertTrue(SharedServerExtension.SharedServerHandle.archiveLogsDirectory(logsDir, firstArchive));
        assertEquals("first run", Files.readString(firstArchive.resolve("latest.log")));
        assertFalse(Files.exists(firstArchive.resolve("nested")));

        Files.writeString(logsDir.resolve("latest.log"), "second run");
        Path secondArchive = tempDir.resolve("artifacts/shared-server");
        assertTrue(SharedServerExtension.SharedServerHandle.archiveLogsDirectory(logsDir, secondArchive));
        assertEquals("first run", Files.readString(firstArchive.resolve("latest.log")));
        assertEquals("second run", Files.readString(secondArchive.resolve("latest.log")));
    }

    private record RawPacket(int id, int type, String payload) {
    }

    private static RawPacket readPacket(DataInputStream in) throws IOException {
        int length = Integer.reverseBytes(in.readInt());
        int id = Integer.reverseBytes(in.readInt());
        int type = Integer.reverseBytes(in.readInt());
        int payloadLen = length - 8;
        byte[] bytes = new byte[payloadLen];
        in.readFully(bytes);
        int realLen = payloadLen;
        while (realLen > 0 && bytes[realLen - 1] == 0) {
            realLen--;
        }
        return new RawPacket(id, type, new String(bytes, 0, realLen, StandardCharsets.UTF_8));
    }

    private static void writePacket(DataOutputStream out, int id, int type, String payload) throws IOException {
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
        int len = payloadBytes.length + 10;
        ByteArrayOutputStream baos = new ByteArrayOutputStream(len + 4);
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeInt(Integer.reverseBytes(len));
        dos.writeInt(Integer.reverseBytes(id));
        dos.writeInt(Integer.reverseBytes(type));
        dos.write(payloadBytes);
        dos.writeShort(0);
        dos.flush();
        out.write(baos.toByteArray());
        out.flush();
    }
}
