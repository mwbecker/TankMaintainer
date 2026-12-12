## Run locally

```source .env && mvn spring-boot:run```


## Docker Compose:


- To build and run docker container for backend:

```docker compose -f tankmaintainerbackend-docker-compose.yml up -d```


- To build and run docker container for mysql 

```docker compose -f tankmaintainer-mysql-docker-compose.yml up -d```


## Heroku

- Setup

```heroku login```

```heroku git:remote -a tankmaintainer-backend```

- Build and push

```git add .```

```git commit -m "Add changes"```

```git push heroku main```

## Agent database access

The read-only agent role needs access to the tank name and archive flag so chat tools can exclude archived
tanks by default. Keep its existing read-only `water_change` grant and add these column-level permissions,
replacing `agent_readonly` with the database role configured by `AGENT_JDBC_DATABASE_USERNAME`:

```sql
GRANT SELECT (id, name, archived) ON TABLE public.tank TO agent_readonly;
```
