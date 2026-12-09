-- StreamFlix: ejecutar en Supabase > SQL Editor
-- Antes, revisa cómo está tu tabla actual:
--   select column_name, data_type from information_schema.columns where table_name = 'peliculas';
-- Si tu tabla tiene otros nombres de columna o el id no es numérico, descomenta la siguiente línea
-- (OJO: borra los datos actuales de peliculas) y vuelve a ejecutar todo:
-- drop table if exists public.peliculas cascade;

create table if not exists public.peliculas (
  id int primary key,
  titulo text not null,
  genero text not null,
  calificacion numeric(3,1) not null default 0,
  youtube_id text not null,
  portada_url text not null,
  es_vip boolean not null default false,
  relacionadas int[] not null default '{}'
);

alter table public.peliculas add column if not exists youtube_id text;
alter table public.peliculas add column if not exists portada_url text;
alter table public.peliculas add column if not exists es_vip boolean not null default false;
alter table public.peliculas add column if not exists relacionadas int[] not null default '{}';

-- Catálogo demo con videos de Blender Foundation (películas abiertas y legales)
insert into public.peliculas (id, titulo, genero, calificacion, youtube_id, portada_url, es_vip, relacionadas) values
  (1, 'Horizonte Cibernético', 'Ciencia Ficción', 8.9, 'R6MlUcmOul8', 'https://picsum.photos/seed/horizonte/600/340', true,  '{2,4}'),
  (2, 'Sombras en Lima',       'Suspenso',        8.4, 'aqz-KE-bpKQ', 'https://picsum.photos/seed/sombras/600/340',   false, '{3}'),
  (3, 'Código Recursivo',      'Acción',          9.1, 'eRsGyueVLvQ', 'https://picsum.photos/seed/codigo/600/340',    true,  '{}'),
  (4, 'Sueños de Elefante',    'Fantasía',        8.2, 'TLkA0RELQ1g', 'https://picsum.photos/seed/elefante/600/340',  false, '{5}'),
  (5, 'Pasos en el Andén',     'Drama',           7.6, 'aqz-KE-bpKQ', 'https://picsum.photos/seed/anden/600/340',     false, '{}'),
  (6, 'Latido Digital',        'Ciencia Ficción', 8.0, 'R6MlUcmOul8', 'https://picsum.photos/seed/latido/600/340',    true,  '{1}')
on conflict (id) do update set
  titulo = excluded.titulo, genero = excluded.genero, calificacion = excluded.calificacion,
  youtube_id = excluded.youtube_id, portada_url = excluded.portada_url,
  es_vip = excluded.es_vip, relacionadas = excluded.relacionadas;

-- Realtime (si ya lo activaste, este bloque no hace daño)
do $$ begin
  alter publication supabase_realtime add table public.peliculas;
exception when duplicate_object then null; end $$;
