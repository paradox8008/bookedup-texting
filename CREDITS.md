# Credits

## Special thanks

Special thanks to **capcom6**, the creator of **SMS Gateway for Android™ (SMSGate)**, for building
it and making it free and open source. SMSGate showed how an Android phone can send automatic
texts from its owner's own number, and BookedUp Texting follows that approach.

- Source: https://github.com/capcom6/android-sms-gateway
- Website: https://sms-gate.app
- License: Apache License 2.0

## What we learned from SMSGate

SMSGate is an open-source app that turns an Android phone into an SMS gateway. Before writing
BookedUp Texting we studied how it works, and took these ideas from it:

- **Sending from the owner's own SIM.** Texts go out through Android's `SmsManager` on the phone's
  own number and plan, rather than through a paid SMS service.
- **A background service with a notification.** A foreground service with a persistent
  notification keeps the app working while the phone is in a pocket.
- **Battery-saving exemption.** The app asks to be exempt from battery optimization so Android
  doesn't put it to sleep and delay texts.
- **Polling a server for queued texts.** The phone checks a server for texts waiting to go out,
  sends them, and reports back whether each one was sent.

## What we did not take

**No SMSGate code or resources were copied into this app.** We read SMSGate's Android manifest
(its permissions and foreground-service types) and its overall design; every line of BookedUp
Texting was written from scratch. BookedUp Texting is inspired by SMSGate and follows its
approach; it does not contain SMSGate's code.

If SMSGate code is ever added to this repo, keep its Apache-2.0 license header on those files and
add a `NOTICE` file crediting it.

## Other open-source software

The app is built with Kotlin, AndroidX (core, appcompat, lifecycle, WorkManager), Material
Components for Android and kotlinx.coroutines, all Apache-2.0. The unit tests also use JUnit 4
(EPL-1.0) and JSON-java (public domain).
