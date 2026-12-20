# 장애 대응 테스트 결과: 20261216-165308-aws-rds

- 측정 시간: 195초, 요청 839건

## 이벤트

| 경과(초) | 이벤트 | 내용 |
|---|---|---|
| 0.3 | baseline_start | 정상 상태 기록 60초 |
| 60.4 | inject | rds reboot-db-instance --force-failover zelo-dev-postgres |
| 135.1 | db_available | RDS 상태 available |
| 135.6 | after_start | 복구 후 60초 더 기록 |

## 프로브별 결과

| 프로브 | 요청 | 실패 | 성공률 | 실패 구간(초) | 장애 후 복구까지 | 응답 p50 | p95 | 최대 |
|---|---|---|---|---|---|---|---|---|
| read | 196 | 0 | 100.0% | - | - | 33ms | 114ms | 133ms |
| db_read | 173 | 2 | 98.8% | 74~95 | 39.3초 | 59ms | 148ms | 3722ms |
| login | 60 | 2 | 96.7% | 75~97 | 39.4초 | 133ms | 212ms | 821ms |
| reissue | 65 | 2 | 96.9% | 0~0, 102~102 | 44.7초 | 31ms | 120ms | 122ms |
| addr_create | 174 | 7 | 96.0% | 71~98 | 40.1초 | 49ms | 129ms | 1523ms |
| addr_delete | 171 | 3 | 98.2% | 71~89 | 39.4초 | 46ms | 130ms | 9746ms |

## 실패 응답

- db_read: status 0 TimeoutError
- login: status 0 TimeoutError
- reissue: status 401
- addr_create: status 409
- addr_delete: status 0 TimeoutError, status 409

## 쓰기 유실 확인

- 성공 응답(201)을 받은 배송지 587건, 삭제 성공(204) 168건
- **유실(성공 응답을 받았는데 서버에 없음): 0건** 
- 삭제 성공을 받았는데 남아 있음: 0건 
- 재발급이 401로 끝난 횟수(원인 미확인): 2
