# AUR Setup Guide

## Prerequisites

1. Create an AUR account at https://aur.archlinux.org/
2. Add your AUR SSH public key (e.g., `~/.ssh/aur.pub`) to your AUR account settings

## Setup Steps

### 1. Register AUR Package

First, register the package name on AUR:

```bash
ssh aur@aur.archlinux.org setup-repo xenon-mdt
```

### 2. Configure GitHub Secrets

Add the following secret to your GitHub repository (Settings → Secrets and variables → Actions):

- **Name**: `AUR_SSH_PRIVATE_KEY`
- **Value**: Contents of your AUR SSH private key file (e.g., `~/.ssh/aur`)

### 3. Initial AUR Package Setup

Clone the AUR repository and add the initial files:

```bash
git clone ssh://aur@aur.archlinux.org/xenon-mdt.git
cd xenon-mdt
cp /path/to/Xenon/aur/PKGBUILD .
cp /path/to/Xenon/aur/.SRCINFO .
git add PKGBUILD .SRCINFO
git commit -m "Initial package setup"
git push
```

## How It Works

1. When you push a tag (e.g., `v2.2.2`), the GitHub Action will:
   - Build the JAR and portable ZIP
   - Create a GitHub Release with the artifacts
   - Automatically update the AUR package with the new version

2. The AUR package will always be synced with the latest release

## Testing Locally

To test the PKGBUILD locally on Arch Linux:

```bash
makepkg -si
```

## Manual AUR Update

If you need to manually update the AUR package:

```bash
git clone ssh://aur@aur.archlinux.org/xenon-mdt.git
cd xenon-mdt
# Edit PKGBUILD to update pkgver
sed -i "s/pkgver=.*/pkgver=2.2.2/" PKGBUILD
sed -i "s/pkgrel=.*/pkgrel=1/" PKGBUILD
updpkgsums
makepkg --printsrcinfo > .SRCINFO
git add PKGBUILD .SRCINFO
git commit -m "Update to v2.2.2"
git push
```
