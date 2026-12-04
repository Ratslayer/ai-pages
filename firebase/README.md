# Family Fridge provisioning

Register the signed Android application app.aipages in Firebase, including its signing certificate SHA-1. Enable Google in Authentication and create a Firestore database. Download the updated Android client configuration into app/google-services.json before building the signed APK. This file contains public client configuration. Keep service account keys out of the app and repository.

Deploy firebase/firestore.rules with firebase deploy --only firestore:rules --project PROJECT_ID. Using the Firebase console or an administrator credential, create a document under households/family/members for each Google account, with its verified email address as the document ID. An enabled boolean field can be set to true when creating the document. Delete the document to revoke access. The mobile client cannot enumerate or modify the roster.
