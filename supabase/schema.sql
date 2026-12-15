-- Lecturial 2: curators' manual schedule changes. Run once in Supabase → SQL Editor.
--
-- Curators are Supabase Auth users (Authentication → Users → Add user, email + password).
-- Which groups a curator looks after is a row per group in curator_groups, added by the
-- project owner (Table Editor or SQL); curators can't change it themselves.
-- Everyone (the app's publishable key) reads the changes; a curator writes only their groups'.

create table if not exists public.curator_groups (
    user_id    uuid not null references auth.users (id) on delete cascade,
    group_name text not null,             -- exactly as the schedule site names it, e.g. «ИОП-ИТ-26/1»
    primary key (user_id, group_name)
);

create table if not exists public.schedule_overrides (
    id             uuid primary key default gen_random_uuid(),
    group_name     text not null,
    date           date not null,
    start_time     text not null check (start_time ~ '^\d{2}:\d{2}$'),  -- the pair it is about («10:20»); a new pair's start for add
    action         text not null check (action in ('cancel', 'change', 'add')),
    -- For change: the fields that differ (null keeps the site's value). For add: the new pair.
    new_start_time text check (new_start_time ~ '^\d{2}:\d{2}$'),
    end_time       text check (end_time ~ '^\d{2}:\d{2}$'),
    discipline     text,
    type           text,
    classroom      text,
    teachers       text[],
    comment        text,
    online_url     text check (online_url is null or online_url ~ '^https://'),
    created_by     uuid not null default auth.uid() references auth.users (id),
    updated_at     timestamptz not null default now(),
    check (action <> 'add' or (end_time is not null and discipline is not null))
);

create index if not exists schedule_overrides_group_date on public.schedule_overrides (group_name, date);

alter table public.curator_groups enable row level security;
alter table public.schedule_overrides enable row level security;

-- New projects don't grant table access to the API roles by default; the policies below still decide which rows.
-- Changes are a soft policy: the app gets what pairs become (schedule_changes below), never the table itself,
-- who changed a pair or when. Curators see the rows of their own groups through the policy below.
revoke all on public.schedule_overrides, public.curator_groups from anon;
grant select on public.schedule_overrides to authenticated;
grant insert, update, delete on public.schedule_overrides to authenticated;
grant select on public.curator_groups to authenticated;
-- The owner's tools with the secret key (assigning curators, checks, a server job) bypass the policies but still need these.
grant select, insert, update, delete on public.curator_groups, public.schedule_overrides to service_role;

-- A curator sees their own groups (the app shows the editor only for them).
drop policy if exists "own groups" on public.curator_groups;
create policy "own groups" on public.curator_groups
    for select to authenticated using (user_id = auth.uid());

-- Nobody reads the changes directly but their curators (the policy below covers select too).
drop policy if exists "read changes" on public.schedule_overrides;

-- What the app reads: a group's changes as pairs, without who made them or when; up to 20 groups (a teacher's week).
create or replace function public.schedule_changes(p_groups text[], p_from date, p_to date)
returns jsonb language sql stable security definer set search_path = '' as $$
    select coalesce(jsonb_agg(jsonb_build_object(
            'id', o.id, 'group_name', o.group_name, 'date', o.date, 'start_time', o.start_time, 'action', o.action,
            'new_start_time', o.new_start_time, 'end_time', o.end_time, 'discipline', o.discipline, 'type', o.type,
            'classroom', o.classroom, 'teachers', o.teachers, 'comment', o.comment, 'online_url', o.online_url)
            order by o.updated_at), '[]'::jsonb)
    from public.schedule_overrides o
    where cardinality(p_groups) <= 20 and p_to - p_from <= 70
      and o.group_name = any(p_groups) and o.date between p_from and p_to
$$;
revoke all on function public.schedule_changes(text[], date, date) from public;
grant execute on function public.schedule_changes(text[], date, date) to anon, authenticated;

-- A curator writes changes only for their own groups, and only as themselves.
drop policy if exists "curators write their groups" on public.schedule_overrides;
create policy "curators write their groups" on public.schedule_overrides
    for all to authenticated
    using (exists (select 1 from public.curator_groups c
                   where c.user_id = auth.uid() and c.group_name = schedule_overrides.group_name))
    with check (created_by = auth.uid() and exists (select 1 from public.curator_groups c
                   where c.user_id = auth.uid() and c.group_name = schedule_overrides.group_name));

-- updated_at follows every edit (the app applies changes in this order).
create or replace function public.touch_updated_at() returns trigger language plpgsql set search_path = '' as $$
begin new.updated_at = now(); return new; end $$;
drop trigger if exists schedule_overrides_touch on public.schedule_overrides;
create trigger schedule_overrides_touch before update on public.schedule_overrides
    for each row execute function public.touch_updated_at();

-- Example, run as the owner: let a curator look after two groups.
-- insert into public.curator_groups (user_id, group_name)
-- select id, g from auth.users, unnest(array['ИОП-ИТ-26/1', 'ИОП-ИТ-26/2']) g where email = 'curator@example.com';


-- ============================================================================================================
-- Shared cache of the schedule site, so phones don't each load schedule.siriusuniversity.ru (it answers only
-- Russian addresses, so the phones fetch it, not this server). A phone asks want_schedule for a group's weeks; when
-- they are older than 30 minutes (and it isn't night), exactly one phone gets a 90-second lease, loads the site and
-- sends the weeks to the function supabase/functions/submit-schedule. An unchanged week is just renewed; a changed
-- one is published only when a second, different phone brings the same version. Published weeks are signed with
-- the project's ECDSA key, so phones can also pass them to each other over Bluetooth and still check them.

create table if not exists public.schedule_snapshots (
    group_name      text not null,
    week_start      date not null,
    payload         text,          -- JSON: {"v":1,"group","weekStart","fetchedAt","data":{"events":…},"overrides":[…]}
    signature       text,          -- base64 ECDSA P-256 / SHA-256 (raw r‖s) over the payload's UTF-8 bytes
    fetched_at      timestamptz,
    events_hash     text,          -- of the published week's site events
    pending_hash    text,          -- a changed version waiting for a second phone
    pending_install text,
    pending_ip      text,
    pending_at      timestamptz,
    primary key (group_name, week_start)
);

create table if not exists public.tracked_groups (
    group_name    text primary key,
    wanted_at     timestamptz not null default now(),
    refreshed_at  timestamptz,
    lease_token   uuid,
    lease_until   timestamptz,
    lease_install text
);
-- Upgrading from the first version of this file.
alter table public.schedule_snapshots alter column payload drop not null, alter column signature drop not null,
    alter column fetched_at drop not null, alter column fetched_at drop default;
alter table public.schedule_snapshots add column if not exists events_hash text, add column if not exists pending_hash text,
    add column if not exists pending_install text, add column if not exists pending_ip text,
    add column if not exists pending_at timestamptz;
alter table public.tracked_groups drop column if exists failures, add column if not exists lease_token uuid,
    add column if not exists lease_until timestamptz, add column if not exists lease_install text;

alter table public.schedule_snapshots enable row level security;
alter table public.tracked_groups enable row level security;
-- No direct access for the app (the table holds phones' IPs of pending versions): only through want_schedule.
revoke all on public.schedule_snapshots, public.tracked_groups from anon, authenticated;
grant select, insert, update, delete on public.schedule_snapshots, public.tracked_groups to service_role;
drop policy if exists "read snapshots" on public.schedule_snapshots;

-- The app's one call per refresh: notes the group as wanted, returns its published weeks in the range, and hands
-- this phone (p_install: a random id of the installation) the refresh when the group is stale, nobody else holds it,
-- it isn't night in Moscow (01–06) and this phone isn't the one whose changed version waits for confirmation.
drop function if exists public.want_schedule(text, date, date);
create or replace function public.want_schedule(p_group text, p_from date, p_to date, p_install text)
returns jsonb language plpgsql security definer set search_path = '' as $$
declare
    g public.tracked_groups;
    lease uuid;
    hour int := extract(hour from now() at time zone 'Europe/Moscow');
begin
    if p_group is null or length(p_group) not between 2 and 40 or p_group !~ '^[0-9A-Za-zА-Яа-яЁё./ _-]+$' then
        raise exception 'bad group';
    end if;
    if p_from is null or p_to is null or p_to < p_from or p_to - p_from > 70 then raise exception 'bad range'; end if;
    if p_install is null or length(p_install) not between 8 and 64 then raise exception 'bad install'; end if;
    if not exists (select 1 from public.tracked_groups where group_name = p_group)
        and (select count(*) from public.tracked_groups where refreshed_at is null) >= 300 then
        raise exception 'busy';
    end if;
    insert into public.tracked_groups (group_name) values (p_group)
        on conflict (group_name) do update set wanted_at = now()
        returning * into g;
    if hour not between 1 and 5
        and (g.refreshed_at is null or g.refreshed_at < now() - interval '30 minutes')
        and (g.lease_until is null or g.lease_until < now())
        and not exists (select 1 from public.schedule_snapshots s where s.group_name = p_group and s.pending_install = p_install)
    then
        lease := gen_random_uuid();
        update public.tracked_groups set lease_token = lease, lease_until = now() + interval '90 seconds', lease_install = p_install
            where group_name = p_group;
    end if;
    return jsonb_build_object(
        'lease', lease,
        'snapshots', coalesce((select jsonb_agg(jsonb_build_object('payload', s.payload, 'signature', s.signature))
            from public.schedule_snapshots s
            where s.group_name = p_group and s.payload is not null and s.week_start between p_from - 6 and p_to), '[]'::jsonb));
end $$;
revoke all on function public.want_schedule(text, date, date, text) from public;
grant execute on function public.want_schedule(text, date, date, text) to anon, authenticated;

-- ------------------------------------------------------------------------------------------------------------
-- The refresher in Yandex Cloud (yandex/refresh-schedule) works with a token of its own, not the project's secret
-- key: the token opens only the four functions below (stale groups, their curators' changes, publishing weeks,
-- forgetting a made-up group). Only its SHA-256 is stored, in a schema the API can't reach. Add a token with:
--   insert into lecturial_private.refresher_tokens (token_hash) values ('<sha256 hex of the token>');
-- and drop the row to revoke it.
create schema if not exists lecturial_private;
revoke all on schema lecturial_private from public, anon, authenticated;
create table if not exists lecturial_private.refresher_tokens (
    token_hash text primary key,
    created_at timestamptz not null default now()
);

create or replace function lecturial_private.check_refresher(p_token text) returns void
language plpgsql security definer set search_path = '' as $$
begin
    if p_token is null or not exists (select 1 from lecturial_private.refresher_tokens
        where token_hash = encode(sha256(convert_to(p_token, 'UTF8')), 'hex')) then
        raise exception 'forbidden' using errcode = '42501';
    end if;
end $$;

create or replace function public.refresher_stale_groups(p_token text, p_limit int, p_stale_minutes int, p_wanted_days int)
returns table (group_name text, refreshed_at timestamptz)
language plpgsql security definer set search_path = '' as $$
begin
    perform lecturial_private.check_refresher(p_token);
    return query select g.group_name, g.refreshed_at from public.tracked_groups g
        where g.wanted_at >= now() - make_interval(days => least(p_wanted_days, 60))
          and (g.refreshed_at is null or g.refreshed_at < now() - make_interval(mins => greatest(p_stale_minutes, 5)))
        -- Groups already loaded come first: names anyone can ask for (never loaded yet) can't push them out.
        order by g.refreshed_at is null, g.refreshed_at limit least(greatest(p_limit, 0), 20);
end $$;

create or replace function public.refresher_overrides(p_token text, p_group text, p_from date, p_to date)
returns setof public.schedule_overrides
language plpgsql security definer set search_path = '' as $$
begin
    perform lecturial_private.check_refresher(p_token);
    return query select * from public.schedule_overrides o
        where o.group_name = p_group and o.date between p_from and p_to order by o.updated_at;
end $$;

-- p_weeks: [{"week_start","payload","signature","events_hash"}]; renews the group and ends any phone's lease.
create or replace function public.refresher_publish(p_token text, p_group text, p_fetched_at timestamptz, p_weeks jsonb)
returns void language plpgsql security definer set search_path = '' as $$
declare w jsonb;
begin
    perform lecturial_private.check_refresher(p_token);
    if p_fetched_at is null or jsonb_typeof(p_weeks) is distinct from 'array' then raise exception 'bad args'; end if;
    if not exists (select 1 from public.tracked_groups where group_name = p_group) then raise exception 'unknown group'; end if;
    if jsonb_array_length(p_weeks) > 6 then raise exception 'too many weeks'; end if;
    for w in select * from jsonb_array_elements(p_weeks) loop
        if abs((w->>'week_start')::date - current_date) > 70 or length(w->>'payload') > 500000 then raise exception 'bad week'; end if;
        insert into public.schedule_snapshots (group_name, week_start, payload, signature, fetched_at, events_hash)
            values (p_group, (w->>'week_start')::date, w->>'payload', w->>'signature', p_fetched_at, w->>'events_hash')
            on conflict (group_name, week_start) do update set payload = excluded.payload, signature = excluded.signature,
                fetched_at = excluded.fetched_at, events_hash = excluded.events_hash,
                pending_hash = null, pending_install = null, pending_ip = null, pending_at = null;
    end loop;
    update public.tracked_groups set refreshed_at = p_fetched_at, lease_token = null, lease_until = null, lease_install = null
        where group_name = p_group;
end $$;

create or replace function public.refresher_drop(p_token text, p_group text) returns void
language plpgsql security definer set search_path = '' as $$
begin
    perform lecturial_private.check_refresher(p_token);
    delete from public.tracked_groups where group_name = p_group and refreshed_at is null;
end $$;

revoke all on function public.refresher_stale_groups(text, int, int, int), public.refresher_overrides(text, text, date, date),
    public.refresher_publish(text, text, timestamptz, jsonb), public.refresher_drop(text, text) from public;
grant execute on function public.refresher_stale_groups(text, int, int, int), public.refresher_overrides(text, text, date, date),
    public.refresher_publish(text, text, timestamptz, jsonb), public.refresher_drop(text, text) to anon;
revoke all on function lecturial_private.check_refresher(text) from public;

-- Optional, anonymous radio-map contributions. Only the day survives on the server.
create table if not exists public.radio_contrib (
    id    bigint generated always as identity primary key,
    day   date not null default current_date,
    floor smallint not null,
    x     real not null,
    y     real not null,
    n     int not null,
    aps   jsonb not null
);
create index if not exists radio_contrib_day on public.radio_contrib (day);
alter table public.radio_contrib enable row level security;
revoke all on public.radio_contrib from public, anon, authenticated, service_role;
revoke all on sequence public.radio_contrib_id_seq from public, anon, authenticated, service_role;
grant select, delete on public.radio_contrib to service_role;

create or replace function public.contribute_radio(p_cells jsonb)
returns int language plpgsql security definer set search_path = '' as $$
declare
    cell jsonb;
    ap record;
    f numeric;
    x numeric;
    y numeric;
    n numeric;
    count_ap int;
begin
    if jsonb_typeof(p_cells) is distinct from 'array' then raise exception 'bad cells'; end if;
    if jsonb_array_length(p_cells) not between 1 and 300 then raise exception 'bad batch size'; end if;
    for cell in select * from jsonb_array_elements(p_cells) loop
        if jsonb_typeof(cell) is distinct from 'object'
            or jsonb_typeof(cell->'f') is distinct from 'number'
            or jsonb_typeof(cell->'x') is distinct from 'number'
            or jsonb_typeof(cell->'y') is distinct from 'number'
            or jsonb_typeof(cell->'n') is distinct from 'number'
            or jsonb_typeof(cell->'ap') is distinct from 'object' then
            raise exception 'bad cell';
        end if;
        f := (cell->>'f')::numeric;
        x := (cell->>'x')::numeric;
        y := (cell->>'y')::numeric;
        n := (cell->>'n')::numeric;
        if f not in (1, 2, 3) or x not between 0 and 380 or y not between 20 and 420
            or n not between 1 and 1000 or n <> trunc(n) then raise exception 'bad cell range'; end if;
        select count(*) into count_ap from jsonb_object_keys(cell->'ap');
        if count_ap not between 5 and 60 then raise exception 'bad ap count'; end if;
        for ap in select * from jsonb_each(cell->'ap') loop
            if ap.key !~ '^[0-9a-f]{2}(:[0-9a-f]{2}){5}$'
                or jsonb_typeof(ap.value) is distinct from 'number' then raise exception 'bad ap'; end if;
            if ap.value::text::numeric not between -100 and -20 then raise exception 'bad rssi'; end if;
        end loop;
    end loop;
    -- Serialize the count and inserts so concurrent requests cannot all pass a stale flood check.
    lock table public.radio_contrib in share row exclusive mode;
    if (select count(*) from public.radio_contrib where day = current_date) + jsonb_array_length(p_cells) > 10000 then
        raise exception 'daily limit';
    end if;
    if (select count(*) from public.radio_contrib) + jsonb_array_length(p_cells) > 100000 then
        raise exception 'table limit';
    end if;
    insert into public.radio_contrib (floor, x, y, n, aps)
        select (c->>'f')::numeric::smallint, round((c->>'x')::numeric, 1)::real,
            round((c->>'y')::numeric, 1)::real, (c->>'n')::numeric::int, c->'ap'
        from jsonb_array_elements(p_cells) c;
    return jsonb_array_length(p_cells);
end $$;
revoke all on function public.contribute_radio(jsonb) from public;
grant execute on function public.contribute_radio(jsonb) to anon, authenticated;

-- ------------------------------------------------------------------------------------------------------------
-- Tutors: the app's tutor mode opens with a personal code checked here, not in the APK. Only a salted SHA-256 of
-- each (random, ~59-bit) code is stored, in the schema the API can't reach. tools/tutor_code.py makes a code and
-- the insert for it; revoke with  delete from lecturial_private.tutors where id = '<id>';  (the tutor's phone
-- leaves the mode on its next start). Wrong codes are limited for everyone together: 30 in 10 minutes.
create table if not exists lecturial_private.tutors (
    id text primary key check (id ~ '^[a-z0-9_-]{1,32}$'),
    salt text not null check (salt ~ '^[0-9a-f]{32}$'),
    code_hash text not null check (code_hash ~ '^[0-9a-f]{64}$'),
    created_at timestamptz not null default now()
);
create table if not exists lecturial_private.tutor_failures (
    at timestamptz not null default now()
);

create or replace function public.tutor_unlock(p_code text) returns text
language plpgsql security definer set search_path = '' as $$
declare
    found text;
begin
    if p_code is null or length(p_code) not between 1 and 200 then return null; end if;
    if (select count(*) from lecturial_private.tutor_failures where at > now() - interval '10 minutes') >= 30 then
        raise exception 'too many attempts' using errcode = '54000';
    end if;
    select t.id into found from lecturial_private.tutors t
        where t.code_hash = encode(sha256(convert_to(t.salt || p_code, 'UTF8')), 'hex');
    if found is null then
        insert into lecturial_private.tutor_failures default values;
        delete from lecturial_private.tutor_failures where at < now() - interval '1 day';
    end if;
    return found;
end $$;

create or replace function public.tutor_active(p_id text) returns boolean
language sql stable security definer set search_path = '' as $$
    select exists (select 1 from lecturial_private.tutors where id = p_id)
$$;

revoke all on lecturial_private.tutors, lecturial_private.tutor_failures from public, anon, authenticated;
revoke all on function public.tutor_unlock(text), public.tutor_active(text) from public;
grant execute on function public.tutor_unlock(text), public.tutor_active(text) to anon, authenticated;
