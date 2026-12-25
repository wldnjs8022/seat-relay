package com.seatrelay.service;

import com.seatrelay.relay.OfferWindow;
import com.seatrelay.store.Notice;
import com.seatrelay.store.NoticeStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;

/**
 * 아직 알리지 못한 제안을 찾아 통신사에 맡긴다.
 *
 * <p>집고, 보내고, 적는다. 보내는 동안에는 공연 잠금도 트랜잭션도 연결도 쥐지 않는다. 그래서 통신사가 느리거나 죽어도 등록과 수락과 만료는
 * 느려지지 않는다. 보내다 죽은 서버의 것은 알렸다는 표시가 없으므로 5초 뒤에 다른 서버가 다시 보낸다. 보냈는데 적기 전에 죽었으면 같은 알림이 한 번
 * 더 간다. 그사이 마감을 미루지 않았으면 번호도 내용도 같아서 통신사가 거를 수 있다.
 *
 * <p>DB는 스레드 하나만 쓴다. 통신사의 답이 한꺼번에 와도 연결을 하나만 쓴다. 이 스레드를 {@code @Scheduled(fixedDelay)}나 스케줄러 빈으로
 * 바꾸면 안 된다. 스위퍼와 스레드 하나를 나눠 쓰게 되어, 여기서 늦는 만큼 만료도 늦는다.
 */
@Component
public class NoticeSender implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(NoticeSender.class);

    /** 서버 하나가 한꺼번에 보내는 알림의 수. 통신사가 답하지 않으면 여기까지만 기다리고 더 집지 않는다. */
    private static final int AT_ONCE = 32;
    /** 서버를 끌 때 보내던 알림의 답을 이만큼까지 기다려 적는다. 그냥 꺼도 빠뜨리지는 않지만 같은 알림이 한 번 더 간다. */
    static final Duration FAREWELL = Carrier.PATIENCE.plusMillis(500);

    /** @param refusal 통신사가 받아 두었다고 답했으면 null */
    private record Answer(Notice notice, Throwable refusal) {
    }

    private final NoticeStore notices;
    private final Carrier carrier;
    private final OfferWindow window;
    private final Duration interval;
    private volatile Thread loop;
    private long quietUntil = System.nanoTime();
    private long restsUntil = System.nanoTime();

    public NoticeSender(NoticeStore notices, Carrier carrier, RelayProperties properties,
            @Value("${relay.notice-interval}") Duration interval) {
        this.notices = notices;
        this.carrier = carrier;
        this.window = properties.offerWindow();
        this.interval = interval;
    }

    @Override
    public void start() {
        loop = Thread.ofPlatform().name("notices").daemon().unstarted(this::run);
        loop.start();
    }

    @Override
    public void stop() {
        Thread last = loop;
        loop = null;
        try {
            last.join(FAREWELL);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return loop != null;
    }

    private void run() {
        BlockingQueue<Answer> answers = new LinkedBlockingQueue<>();
        int underWay = 0;
        List<Notice> unwritten = List.of();
        try {
            while (isMine() || underWay > 0 || !unwritten.isEmpty()) {
                // 끄는 중이면 더 집지 않고, 보내던 것의 답만 기다려 적는다.
                underWay += isMine() ? sendDue(AT_ONCE - underWay, answers) : 0;
                List<Answer> heard = hear(answers);
                underWay -= heard.size();
                unwritten = writeDown(heard, unwritten);
            }
        } catch (InterruptedException e) {
            // 아무도 이 스레드를 깨우지 않는다.
        }
    }

    private boolean isMine() {
        return loop == Thread.currentThread();
    }

    /** 보낼 때가 된 알림을 {@code room}개까지 집어 저마다 따로 보낸다. 보낸 수를 돌려준다. */
    private int sendDue(int room, Queue<Answer> answers) {
        int sent = 0;
        try {
            boolean resting = System.nanoTime() - restsUntil < 0;
            List<Notice> due = room == 0 || resting ? List.of() : notices.claim(room, window);
            for (Notice notice : due) {
                Thread.startVirtualThread(() -> answers.add(send(notice)));
                sent++;
            }
        } catch (Throwable e) {
            warn("Could not look for offers to tell about; trying again", e);
        }
        return sent;
    }

    /** 무슨 일이 있어도 답을 돌려준다. 답이 없으면 자리 하나를 영영 잃는다. */
    private Answer send(Notice notice) {
        try {
            carrier.take(notice);
            return new Answer(notice, null);
        } catch (Throwable e) {
            return new Answer(notice, e);
        }
    }

    /** 그동안 온 답을 모두 듣는다. 없으면 {@code interval}까지 기다린다. 답이 오는 대로 다시 집으러 가야 한꺼번에 나온 제안이 밀리지 않는다. */
    private List<Answer> hear(BlockingQueue<Answer> answers) throws InterruptedException {
        List<Answer> heard = new ArrayList<>();
        Answer first = answers.poll(interval.toMillis(), TimeUnit.MILLISECONDS);
        if (first != null) {
            heard.add(first);
            answers.drainTo(heard);
        }
        return heard;
    }

    /**
     * 통신사가 받은 것을 적는다. 다른 트랜잭션이 쥔 행에는 적지 못하므로, 그런 것은 다음 차례에 다시 적도록 돌려준다.
     *
     * @param unwritten 지난번에 적지 못한 것
     */
    private List<Notice> writeDown(List<Answer> heard, List<Notice> unwritten) {
        List<Notice> told = new ArrayList<>(unwritten);
        List<Notice> neverLeft = new ArrayList<>();
        for (Answer answer : heard) {
            if (answer.refusal() == null) {
                told.add(answer.notice());
            } else {
                warnOfRefusal(answer);
            }
            if (answer.refusal() instanceof Carrier.Unreachable) {
                neverLeft.add(answer.notice());
            }
        }
        if (!neverLeft.isEmpty()) {
            // 통신사에 닿지 못하는 서버는 곧바로 실패하므로 누구보다 자주 집으러 온다. 집은 것을 5초씩 쥐고 있으면, 닿는 서버가 있어도 알림이 자꾸
            // 늦는다. 그래서 바로 돌려놓고, 다른 서버가 한 번은 집으러 올 만큼 쉰다.
            restsUntil = System.nanoTime() + interval.multipliedBy(2).toNanos();
        }
        List<Notice> left = List.of();
        try {
            left = notices.markTold(told);
            notices.putBack(neverLeft);
        } catch (Throwable e) {
            warn("Could not write down what the carrier answered; telling again", e);
        }
        return left;
    }

    /** DB에 닿지 못하는 동안에는 1초에 한 번쯤 실패한다. 그때는 까닭 한 줄만 남긴다. */
    private static void warn(String failure, Throwable e) {
        if (e instanceof DataAccessResourceFailureException noDatabase) {
            log.warn("{}: {}", failure, noDatabase.getMostSpecificCause().toString());
        } else {
            log.warn(failure, e);
        }
    }

    /** 통신사가 죽어 있으면 알림마다 몇 초에 한 번씩 실패한다. 로그는 1분에 하나만 남긴다. */
    private void warnOfRefusal(Answer refused) {
        if (System.nanoTime() - quietUntil >= 0) {
            log.warn("The carrier did not take the notice of offer {}; trying again (more of these stay unlogged for a minute)",
                    refused.notice().offerId(), refused.refusal());
            quietUntil = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        }
    }
}
