package com.server.zelo.common.lock;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Slf4j
@Service
@RequiredArgsConstructor
public class LockDistributeService {

    private static final long WAIT_TIME_SECONDS = 3;
    // leaseTime을 주면 watchdog이 꺼져서, 해제가 안 된 락도 이 시간 뒤에 저절로 사라진다. 없으면 watchdog이 락을 계속 연장해서 DB 장애(failover) 뒤에 락이 영구히 남았다
    private static final long LEASE_TIME_SECONDS = 60;

    private final RedissonClient redissonClient;

    public <T> T execute(String key, Supplier<T> supplier) {
        RLock lock = redissonClient.getLock(key);

        boolean acquired;
        try {
            acquired = lock.tryLock(WAIT_TIME_SECONDS, LEASE_TIME_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.TIMEOUT_EXCEPTION);
        }

        if (!acquired) {
            throw new BusinessException(ErrorCode.TIMEOUT_EXCEPTION);
        }

        try {
            return supplier.get();
        } finally {
            release(lock, key);
        }
    }

    // 해제가 안 된 채 남는 락의 원인을 추적하려고, 해제를 건너뛰거나 실패한 경우를 로그로 남긴다
    // 해제 예외를 던지면 로직의 결과나 원래 예외를 덮어쓰므로 삼키고, 남은 락은 유효 시간(60초)이 지나면 사라진다
    private void release(RLock lock, String key) {
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
                return;
            }
            log.warn("락을 해제하지 않음, 현재 스레드가 소유하지 않음(유효 시간 만료 가능) key={}", key);
        } catch (RuntimeException e) {
            log.warn("락 해제 실패, 유효 시간이 지나면 사라짐 key={}", key, e);
        }
    }

    public void execute(String key, Runnable runnable) {
        execute(key, () -> {
            runnable.run();
            return null;
        });
    }

}
