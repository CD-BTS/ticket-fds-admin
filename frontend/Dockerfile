# ---------------------------------------------------------------
# 관리자 화면 이미지 (#65): 정적 파일 + /api 프록시(nginx)
#   build   : Vite 운영 빌드. 브라우저는 같은 origin의 /api를 호출한다.
#   runtime : nginx가 정적 파일을 서빙하고 /api/를 BTS로 넘긴다.
# 관리자 키는 이미지에 넣지 않는다. 화면에서 입력한 키를 X-API-Key로 보낸다.
# 관리자 화면은 공개 인터넷에 열지 않는다(deploy 구성은 허용 IP만 받는 도메인과 127.0.0.1에만 연다).
# ---------------------------------------------------------------
FROM node:20-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY index.html tsconfig.json tsconfig.app.json vite.config.ts ./
COPY src src
RUN npm run build

FROM nginx:1.27-alpine
COPY nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist /usr/share/nginx/html
ENV BTS_API_UPSTREAM=http://bts:8080
EXPOSE 80
