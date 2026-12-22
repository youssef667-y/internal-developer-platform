# Notes web: an example static site

The frontend of the [notes](../notes) service, deployed as a static site (Phase 3 item 3,
[ADR 0024](../../docs/adr/0024-static-sites.md)): plain HTML and JavaScript in `site/`, no build
step. It calls `/api/notes` on its own address; the site's CloudFront distribution sends `/api/*`
to the application's notes service with the `/api` prefix removed, so there is no CORS and no API
URL to configure.

Caching: files under `assets/` are cached by browsers for a year, which suits the content-hashed
names that Vite and similar tools put there. Everything else, like this example's `app.js`, is
revalidated on every request, so a new build shows at once.

## Deploy

1. In an application with the notes service running (see [its README](../notes/README.md)), add a
   static site named `web` with **API service** `notes`.
2. Upload `site/` zipped, with `index.html` at the root of the archive:

   ```powershell
   Compress-Archive -Path site\* -DestinationPath notes-web.zip -Force
   ```

   or, from the command line, with a token as in the API docs:

   ```bash
   (cd site && zip -r ../notes-web.zip .)
   curl -H "Authorization: Bearer $TOKEN" -F name=web -F api=notes -F archive=@notes-web.zip \
     https://<platform>/api/applications/<application id>/sites
   ```

3. The distribution takes about 5 minutes to create; the site then shows at its `*.cloudfront.net`
   address. Upload a changed build from the site's page (or `POST /sites/{id}/revisions`), and
   serve an earlier build again from its list of builds.
