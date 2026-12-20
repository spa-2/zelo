# 장애 대응 테스트 결과: 20261216-160632-aws-rds

- 측정 시간: 189초, 요청 779건

## 이벤트

| 경과(초) | 이벤트 | 내용 |
|---|---|---|
| 0.1 | baseline_start | 정상 상태 기록 60초 |
| 60.2 | inject | rds reboot-db-instance --force-failover zelo-dev-postgres |
| 129.2 | db_available | RDS 상태 available |
| 129.9 | after_start | 복구 후 60초 더 기록 |

## 프로브별 결과

| 프로브 | 요청 | 실패 | 성공률 | 실패 구간(초) | 장애 후 복구까지 | 응답 p50 | p95 | 최대 |
|---|---|---|---|---|---|---|---|---|
| read | 190 | 0 | 100.0% | - | - | 32ms | 107ms | 123ms |
| db_read | 176 | 1 | 99.4% | 65~75 | 20.6초 | 58ms | 141ms | 4757ms |
| login | 61 | 1 | 98.4% | 66~76 | 20.7초 | 132ms | 220ms | 2930ms |
| reissue | 64 | 1 | 98.4% | 78~78 | 20.8초 | 31ms | 112ms | 122ms |
| addr_create | 145 | 15 | 89.7% | 64~123 | 63.9초 | 47ms | 124ms | 184ms |
| addr_delete | 143 | 13 | 90.9% | 64~122 | 63.8초 | 44ms | 125ms | 1042ms |

## 실패 응답

- db_read: status 0 TimeoutError
- login: status 0 TimeoutError
- reissue: status 401
- addr_create: status 409
- addr_delete: status 0 TimeoutError, status 409

## 쓰기 유실 확인

- 성공 응답(201)을 받은 배송지 550건, 삭제 성공(204) 130건
- **유실(성공 응답을 받았는데 서버에 없음): 0건** 
- 삭제 성공을 받았는데 남아 있음: 0건 
- 재발급이 401로 끝난 횟수(원인 미확인): 1
