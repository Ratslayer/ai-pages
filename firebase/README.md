# Family Fridge provisioning

Family Fridge uses the default Firestore database in `fridge-517018`, in `europe-north1`. The Android app is registered in this project as `app.aipages`. Download its public client configuration from **Project settings → Your apps → AI Pages** to `app/google-services.json` before building.

The existing Android signing certificate and Google OAuth clients are registered together in the original project. In `fridge-517018`, **Authentication → Sign-in method → Google → Safelist client IDs from external projects** includes both the original Android client and the web client requested by `SharedFridge`. Firebase then issues the household session in `fridge-517018`.

Deploy `firebase/firestore.rules` with `firebase deploy --only firestore:rules --project fridge-517018`. To grant household access, create a document under `households/family/members` using the Google account’s verified email address as the document ID. Membership depends on the document’s existence. Delete it to revoke access.
