# 口腔就诊登记 · 云端登录（免费 Supabase）

1. 打开 supabase.com，用邮箱/GitHub 注册（免费，不绑卡），新建项目（地区选 Singapore）。
2. 项目里打开 SQL Editor，粘贴下面 SQL 点 Run（只做一次）：

```sql
create table if not exists public.oral_records (
  user_id uuid primary key references auth.users(id) on delete cascade,
  data jsonb not null default '[]',
  updated_at timestamptz default now()
);
alter table public.oral_records enable row level security;
create policy "own records" on public.oral_records
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);
```

3. 项目 Settings → API，复制 Project URL 和 anon public key。
4. 打开 App 点「云端登录」，填 URL、anon key、邮箱、密码，点「注册新账号」；去邮箱点确认链接后回来点「登录并同步」。
5. 以后换手机：装 App，填同样的 URL/key/邮箱/密码登录，记录自动拉下来；本机新增/修改后约3秒自动同步云端。

注意：anon key 不是密码，可以填在 App 里；真正保护数据的是邮箱密码+行级安全策略，别人登不进你的账号就看不到记录。删除的记录在多设备合并时可能被另一台旧数据带回，重要数据请定期导出 CSV 备份。
