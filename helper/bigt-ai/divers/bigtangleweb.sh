export BIGT_AI_URL=https://p.bigtangle.org:18088/
export BIG_AI_VERSION=2023-07-19 

docker rm -f    bigtangle-web
docker run -d  -t     \
-e BIGT_AI_URL=$BIGT_AI_URL  -e BIGT_AI_URL=$BIGT_AI_URL -e SSL=false \
 --name=bigtangle-web  -h bigtangle-web   j0904cui/bigtangle-web:$BIG_AI_VERSION

 