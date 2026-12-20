# 장애 대응 테스트 결과: 20261216-162926-aws-rds

- 측정 시간: 194초, 요청 792건

## 이벤트

| 경과(초) | 이벤트 | 내용 |
|---|---|---|
| 0.3 | baseline_start | 정상 상태 기록 60초 |
| 60.4 | inject | rds reboot-db-instance --force-failover zelo-dev-postgres |
| 134.3 | db_available | RDS 상태 available |
| 134.7 | after_start | 복구 후 60초 더 기록 |

## 프로브별 결과

| 프로브 | 요청 | 실패 | 성공률 | 실패 구간(초) | 장애 후 복구까지 | 응답 p50 | p95 | 최대 |
|---|---|---|---|---|---|---|---|---|
| read | 195 | 0 | 100.0% | - | - | 32ms | 108ms | 148ms |
| db_read | 175 | 2 | 98.9% | 75~96 | 36.6초 | 57ms | 143ms | 184ms |
| login | 60 | 1 | 98.3% | 75~85 | 35.0초 | 134ms | 210ms | 8438ms |
| reissue | 64 | 2 | 96.9% | 0~0, 96~96 | 38.6초 | 31ms | 112ms | 130ms |
| addr_create | 150 | 15 | 90.0% | 73~132 | 72.6초 | 51ms | 130ms | 147ms |
| addr_delete | 148 | 13 | 91.2% | 73~131 | 72.6초 | 45ms | 125ms | 1033ms |

## 실패 응답

- db_read: status 0 TimeoutError
- login: status 0 TimeoutError
- reissue: status 401
- addr_create: status 409
- addr_delete: status 0 TimeoutError, status 409

## 쓰기 유실 확인

- 성공 응답(201)을 받은 배송지 555건, 삭제 성공(204) 135건
- **유실(성공 응답을 받았는데 서버에 없음): 0건** 
- 삭제 성공을 받았는데 남아 있음: 0건 
- 재발급이 401로 끝난 횟수(원인 미확인): 2
