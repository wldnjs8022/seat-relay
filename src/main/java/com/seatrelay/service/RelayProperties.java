package com.seatrelay.service;

import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayEngine;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.yml의 {@code relay}.
 *
 * @param offerWindow 한 사람에게 답할 시간을 얼마나 줄지
 * @param maxOffers 한 번 줄을 서서 받을 수 있는 제안의 수
 * @param sweepInterval 마감이 지난 제안을 찾아 도는 간격
 */
@ConfigurationProperties("relay")
public record RelayProperties(OfferWindow offerWindow, int maxOffers, Duration sweepInterval) {

    public RelayProperties {
        // 마감을 OUTAGE만큼 넘겨 찾은 제안에는 시간을 새로 준다. 스위퍼가 그보다 뜸하게 돌면 서버가 멈춘 적이 없는데도 시간을 새로 받는
        // 제안이 생기고, 답할 시간의 길이에 따라서는 영영 끝나지 않는다.
        if (sweepInterval.multipliedBy(2).compareTo(RelayEngine.OUTAGE) > 0) {
            throw new IllegalArgumentException(
                    "relay.sweep-interval must be at most half of " + RelayEngine.OUTAGE + ": " + sweepInterval);
        }
    }
}
