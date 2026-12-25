package com.seatrelay.lab;

import com.seatrelay.SeatRelayApplication;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** 따로 도는 JVM에 띄운 서버 한 대. 운영체제 신호로 죽이고 멈춘다. */
final class ServerProcess implements AutoCloseable {

    /** 포트 번호. DB에는 이 이름으로 연결한다. */
    final String name;
    final String url;
    private final List<String> command = new ArrayList<>();
    private final Path log;
    private Process process;

    ServerProcess(Class<?> main, int port, Path log, List<String> settings) {
        this.name = "" + port;
        this.url = "http://127.0.0.1:" + port;
        this.log = log;
        command.addAll(List.of(ProcessHandle.current().info().command().orElseThrow(), "-Xmx256m", "-XX:TieredStopAtLevel=1",
                "-cp", classpath(main), main.getName(), "--server.port=" + port, "--relay.server-name=" + port));
        command.addAll(settings);
        // 실험을 도중에 끊어도 서버를 남기지 않는다.
        Runtime.getRuntime().addShutdownHook(new Thread(this::close));
    }

    /** 진짜 서버에는 진짜 코드만 준다. 테스트 클래스가 함께 있으면 컴포넌트 스캔이 테스트용 설정까지 집는다. */
    private static String classpath(Class<?> main) {
        String all = System.getProperty("java.class.path");
        if (main != SeatRelayApplication.class) {
            return all;
        }
        return Arrays.stream(all.split(File.pathSeparator))
                .filter(entry -> !entry.endsWith(File.separator + "test")).collect(Collectors.joining(File.pathSeparator));
    }

    void start() throws IOException {
        process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
    }

    /** kill -9. 하던 일을 마칠 틈이 없다. */
    void kill() throws InterruptedException {
        process.destroyForcibly();
        process.waitFor();
    }

    /** kill -STOP. 살아 있고 연결도 그대로지만 한 줄도 실행하지 못한다. 긴 GC나 멈춘 가상 머신과 같다. */
    void freeze() throws IOException, InterruptedException {
        signal("STOP");
    }

    void thaw() throws IOException, InterruptedException {
        signal("CONT");
    }

    private void signal(String name) throws IOException, InterruptedException {
        int exit = new ProcessBuilder("kill", "-" + name, "" + process.pid()).inheritIO().start().waitFor();
        if (exit != 0) {
            throw new IllegalStateException("kill -" + name + " failed with " + exit);
        }
    }

    void awaitHealthy(HttpClient http) throws InterruptedException {
        long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < giveUp) {
            if (!process.isAlive()) {
                throw new IllegalStateException("server " + url + " exited while starting; see " + log);
            }
            try {
                HttpRequest ask = HttpRequest.newBuilder(URI.create(url + "/actuator/health"))
                        .timeout(Duration.ofSeconds(1)).build();
                if (http.send(ask, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException e) {
                // 아직 뜨는 중이다.
            }
            Thread.sleep(50);
        }
        throw new IllegalStateException("server " + url + " did not start; see " + log);
    }

    @Override
    public void close() {
        if (process != null) {
            process.destroyForcibly();
        }
    }
}
