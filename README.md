# JiejieBox for Android

The JiejieBox Android client (`io.github.piggycatbitshadow.jiejiebox`), built on the
[sing-box-for-android](https://github.com/SagerNet/sing-box-for-android) client and packaged with the
JiejieBox kernel instead of an upstream core.

It is a separate product from upstream SFA and from Satelite, the older JiejieBox Android client. It
installs and runs alongside both, and it does not import either one's data.

## Releases and updates

APKs are published from the JiejieBox kernel's GitHub Releases
([Piggy-Cat-bit-shadow/JiejieBox](https://github.com/Piggy-Cat-bit-shadow/JiejieBox/releases)); the
in-app update checker reads that release channel, not an upstream one.

## Documentation

The upstream client documentation still describes the UI this client is built from, and is the
reference for anything this repository does not override:
https://sing-box.sagernet.org/installation/clients/sfa/

## License

```
Copyright (C) 2022 by nekohasekai <contact-sagernet@sekai.icu>

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program. If not, see <http://www.gnu.org/licenses/>.

In addition, no derivative work may use the name or imply association
with this application without prior consent.
```

Under the license, that forks of the app are not allowed to be listed on F-Droid or other app stores
under the original name.
