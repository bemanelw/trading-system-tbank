create table if not exists terminal_position (
    id uuid primary key,
    mode varchar(16) not null,
    account_id text not null,
    long_uid text not null,
    long_ticker text not null,
    long_lots bigint not null check (long_lots > 0),
    long_limit numeric(24,9) not null check (long_limit > 0),
    short_uid text not null,
    short_ticker text not null,
    short_lots bigint not null check (short_lots > 0),
    short_limit numeric(24,9) not null check (short_limit > 0),
    long_first boolean not null,
    phase varchar(16) not null,
    created_at timestamptz not null default now()
);
create unique index if not exists terminal_one_position on terminal_position ((1)) where phase <> 'CLOSED';
create index if not exists terminal_position_created on terminal_position (created_at);
create index if not exists terminal_position_closed_account
    on terminal_position (mode, account_id, created_at desc, id) where phase = 'CLOSED';

create table if not exists terminal_order (
    id uuid primary key,
    position_id uuid not null references terminal_position(id),
    instrument_uid text not null,
    ticker text not null,
    side varchar(8) not null,
    lots bigint not null check (lots > 0),
    limit_price numeric(24,9) not null check (limit_price > 0),
    entry boolean not null,
    status varchar(32) not null,
    filled bigint not null check (filled between 0 and lots),
    broker_id text,
    average_price numeric(24,9),
    commission numeric(24,9),
    created_at timestamptz not null default now()
);
create index if not exists terminal_order_position on terminal_order (position_id, created_at);
create index if not exists terminal_order_created on terminal_order (created_at desc);
alter table terminal_order add column if not exists lot_size integer check (lot_size > 0);
alter table terminal_order add column if not exists is_future boolean not null default false;
alter table terminal_position add column if not exists short_future boolean not null default false;
