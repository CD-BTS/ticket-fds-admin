# BTS 앞단 리버스 프록시: TLS 종료, 호스트 이름별 라우팅, 관리자 화면 접근 주소 제한.
FROM nginx:1.27-alpine
COPY default.conf.template /etc/nginx/templates/default.conf.template
# 공식 이미지의 /docker-entrypoint.d/*.sh는 실행 권한이 있어야 실행된다. 체크아웃 권한과 관계없이 붙인다.
COPY 15-admin-allow.sh /docker-entrypoint.d/15-admin-allow.sh
RUN sed -i 's/\r$//' /docker-entrypoint.d/15-admin-allow.sh && chmod 755 /docker-entrypoint.d/15-admin-allow.sh
