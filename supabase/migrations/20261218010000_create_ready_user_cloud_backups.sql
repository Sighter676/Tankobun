create table if not exists public.ready_user_cloud_backups (
    anilist_user_id bigint primary key check (anilist_user_id > 0),
    payload jsonb not null,
    updated_at timestamptz not null default now()
);

alter table public.ready_user_cloud_backups enable row level security;

revoke all on table public.ready_user_cloud_backups from public, anon, authenticated;
grant select, insert, update, delete on table public.ready_user_cloud_backups to service_role;

create or replace function public.ready_user_cloud_backups_touch_updated_at()
returns trigger
language plpgsql
set search_path = public
as $$
begin
    new.updated_at = now();
    return new;
end;
$$;

drop trigger if exists ready_user_cloud_backups_touch_updated_at
    on public.ready_user_cloud_backups;

create trigger ready_user_cloud_backups_touch_updated_at
before update on public.ready_user_cloud_backups
for each row execute function public.ready_user_cloud_backups_touch_updated_at();
