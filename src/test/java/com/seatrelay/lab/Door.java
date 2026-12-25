package com.seatrelay.lab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * 다른 프로세스에서 도는 서버를 정해 둔 자리에 붙들어 두는 문. 폴더가 있으면 닫힌 것이다. 그 자리에 온 스레드는 폴더 안에 이름을 적고 폴더가
 * 없어질 때까지 기다린다.
 */
record Door(Path folder) {

    void shut() throws IOException {
        Files.createDirectories(folder);
    }

    /** 문 앞에서 기다리는 스레드의 수. */
    int waiting() throws IOException {
        try (Stream<Path> names = Files.list(folder)) {
            return (int) names.count();
        }
    }

    void open() throws IOException {
        Files.move(folder, folder.resolveSibling(folder.getFileName() + "-" + System.nanoTime()));
    }

    void pass(String name) {
        try {
            Files.createFile(folder.resolve(name));
        } catch (NoSuchFileException e) {
            // 열려 있다.
            return;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        while (Files.exists(folder)) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
