import { initializeApp } from "https://www.gstatic.com/firebasejs/10.14.1/firebase-app.js";
import { getAuth, GoogleAuthProvider } from "https://www.gstatic.com/firebasejs/10.14.1/firebase-auth.js";
import { getFirestore } from "https://www.gstatic.com/firebasejs/10.14.1/firebase-firestore.js";

export const APP_VERSION = "1.0.0";
export const GITHUB_REPO = "astetris/linker-droid";
export const ADMIN_EMAIL = "YOUR_ADMIN_EMAIL@example.com".trim().toLowerCase();

export const firebaseConfig = {
  apiKey: "AIzaSyC-PNOuaHGOSeJ1wAYRIK7IXDBW8Nfqo4k",
  authDomain: "linker-droid.firebaseapp.com",
  projectId: "linker-droid",
  storageBucket: "linker-droid.firebasestorage.app",
  messagingSenderId: "447858658087",
  appId: "1:447858658087:web:124478acce95cdcc7f3702",
  measurementId: "G-6C6H0KR7TM"
};

export const app = initializeApp(firebaseConfig);
export const auth = getAuth(app);
export const googleProvider = new GoogleAuthProvider();
export const db = getFirestore(app);
