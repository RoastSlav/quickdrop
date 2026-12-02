-- Optional canonical public URL of this QuickDrop instance (e.g. https://drop.example.com).
-- Used to build clickable links in Discord and email notifications without relying on
-- untrusted request headers or an active HTTP request.
ALTER TABLE app_settings ADD COLUMN public_base_url TEXT;
