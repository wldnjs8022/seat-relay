package com.seatrelay.service;

import com.seatrelay.relay.OfferWindow;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.yml의 {@code relay}.
 *
 * @param offerWindow 한 사람에게 답할 시간을 얼마나 줄지
 * @param sweepInterval 마감이 지난 제안을 찾아 도는 간격
 */
@ConfigurationProperties("relay")
public record RelayProperties(OfferWindow offerWindow, Duration sweepInterval) {
}
