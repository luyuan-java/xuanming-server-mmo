package com.game.ops;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@link CommandRunner} 的真实实现。 */
final class ProcessRunner implements CommandRunner {

    private static final Pattern FORWARDING = Pattern.compile("Forwarding from 127\\.0\\.0\\.1:(\\d+) -> \\d+");
    private static final Duration FORWARD_TIMEOUT = Duration.ofSeconds(30);
    private static final int TIMED_OUT = 124;

    @Override
    public Result run(List<String> command, String stdin, Duration timeout) {
        Process process = start(command);
        // 两路输出都要边跑边读：管道满了子进程会停住
        CompletableFuture<String> stdout = read(process.getInputStream());
        CompletableFuture<String> stderr = read(process.getErrorStream());
        try (OutputStream in = process.getOutputStream()) {
            if (stdin != null) {
                in.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // 子进程没读完就退出了：原因在它的退出码与 stderr 里
        }
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new Result(TIMED_OUT, "", "timed out after " + timeout.toSeconds() + " s");
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            throw interrupted(command);
        }
        return new Result(process.exitValue(), stdout.join(), stderr.join());
    }

    @Override
    public Tunnel forward(List<String> command) {
        Process process = start(command);
        CompletableFuture<String> stderr = read(process.getErrorStream());
        CompletableFuture<Integer> port = new CompletableFuture<>();
        Thread.ofVirtual().name("port-forward").start(() -> {
            // 报出端口之后还要一直读：每来一条连接它就打一行，没人读会写满管道
            try (BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line = out.readLine(); line != null; line = out.readLine()) {
                    Matcher matcher = FORWARDING.matcher(line);
                    if (matcher.find()) {
                        port.complete(Integer.parseInt(matcher.group(1)));
                    }
                }
            } catch (IOException e) {
                // 关隧道时读端会断
            }
            port.complete(-1);
        });
        int localPort;
        try {
            localPort = port.get(FORWARD_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            throw interrupted(command);
        } catch (TimeoutException e) {
            process.destroyForcibly();
            throw OpsFailure.failed("no port within " + FORWARD_TIMEOUT.toSeconds() + " s from: " + String.join(" ", command));
        } catch (ExecutionException e) {
            process.destroyForcibly();
            throw new IllegalStateException(e);
        }
        if (localPort < 0) {
            process.destroyForcibly();
            throw OpsFailure.failed(String.join(" ", command) + " failed: " + stderr.join().strip());
        }
        return new Tunnel() {
            @Override
            public int localPort() {
                return localPort;
            }

            @Override
            public void close() {
                process.destroyForcibly();
            }
        };
    }

    private static Process start(List<String> command) {
        try {
            return new ProcessBuilder(command).start();
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot start " + command.get(0) + ": " + e.getMessage());
        }
    }

    private static CompletableFuture<String> read(InputStream stream) {
        CompletableFuture<String> text = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (stream) {
                text.complete(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                text.complete("");
            }
        });
        return text;
    }

    private static OpsFailure interrupted(List<String> command) {
        Thread.currentThread().interrupt();
        return OpsFailure.failed("interrupted while running " + command.get(0));
    }
}
