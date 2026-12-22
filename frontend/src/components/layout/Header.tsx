'use client';

import React, { useEffect, useState } from 'react';
import Link from 'next/link';
import { usePathname, useRouter } from 'next/navigation';
import {
  ArrowLeftRight,
  Bell,
  BookOpen,
  Bot,
  ChartPie,
  CreditCard,
  Handshake,
  House,
  IdCard,
  Inbox,
  Landmark,
  ListOrdered,
  Lock,
  LogOut,
  Menu,
  Scale,
  Send,
  ShieldCheck,
  Share2,
  Siren,
  Sparkles,
  UserRound,
  Wallet,
  X,
  type LucideIcon,
} from 'lucide-react';
import { useAuth } from '@/lib/auth/context';
import { canUseOperations } from '@/lib/auth/roles';

type NavLink = { href: string; label: string; icon: LucideIcon };
type NavGroup = { label: string; links: NavLink[] };

// Grouped the way retail banking apps are: everyday banking first, then services and help,
// then the AI tools, then staff-only operations.
const groups: NavGroup[] = [
  {
    label: 'Banking',
    links: [
      { href: '/dashboard', label: 'Home', icon: House },
      { href: '/accounts', label: 'Accounts', icon: Wallet },
      { href: '/transactions', label: 'Activity', icon: ListOrdered },
      { href: '/payments', label: 'Payments', icon: Send },
      { href: '/spending', label: 'Spending', icon: ChartPie },
      { href: '/cards', label: 'Cards', icon: CreditCard },
    ],
  },
  {
    label: 'Services',
    links: [
      { href: '/disputes', label: 'Disputes', icon: Scale },
      { href: '/kyc', label: 'Identity check', icon: IdCard },
      { href: '/data-sharing', label: 'Data sharing', icon: Share2 },
      { href: '/notifications', label: 'Notifications', icon: Bell },
      { href: '/profile', label: 'Profile', icon: UserRound },
    ],
  },
  {
    label: 'AI assistance',
    links: [
      { href: '/ai-assistant', label: 'AI Assistant', icon: Sparkles },
      { href: '/mandates', label: 'AI mandates', icon: Bot },
      { href: '/agent-payments', label: 'Agent approvals', icon: Handshake },
      { href: '/knowledge', label: 'Knowledge', icon: BookOpen },
    ],
  },
];

const operations: NavLink[] = [
  { href: '/operations/kyc', label: 'KYC review', icon: IdCard },
  { href: '/operations/disputes', label: 'Dispute review', icon: Scale },
  {
    href: '/operations/payments',
    label: 'Payment reconciliation',
    icon: Landmark,
  },
  { href: '/operations/held-transfers', label: 'Held transfers', icon: Inbox },
  { href: '/operations/incidents', label: 'Incidents', icon: Siren },
];

// The phone tab bar keeps the five places customers go most.
const tabs: NavLink[] = [
  { href: '/dashboard', label: 'Home', icon: House },
  { href: '/accounts', label: 'Accounts', icon: Wallet },
  { href: '/transactions', label: 'Activity', icon: ListOrdered },
  { href: '/payments', label: 'Pay', icon: ArrowLeftRight },
  { href: '/cards', label: 'Cards', icon: CreditCard },
];

function isCurrent(pathname: string, href: string) {
  if (href === '/dashboard') return pathname === href;
  return pathname === href || pathname.startsWith(`${href}/`);
}

function initials(name: string) {
  const parts = name.split(/[\s._-]+/).filter(Boolean);
  const letters =
    parts.length > 1 ? parts[0][0] + parts[1][0] : name.slice(0, 2);
  return (letters || '?').toUpperCase();
}

function NavItem({
  link,
  pathname,
  onNavigate,
}: {
  link: NavLink;
  pathname: string;
  onNavigate: () => void;
}) {
  const current = isCurrent(pathname, link.href);
  const Icon = link.icon;
  return (
    <Link
      href={link.href}
      aria-current={current ? 'page' : undefined}
      onClick={onNavigate}
      className={`flex items-center gap-3 rounded-xl px-3 py-2 text-sm font-medium focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#d7b56a] ${
        current
          ? 'bg-white/10 text-white'
          : 'text-canvas/75 hover:bg-white/5 hover:text-white'
      }`}
    >
      <Icon className='h-4 w-4 shrink-0' strokeWidth={1.9} aria-hidden='true' />
      {link.label}
    </Link>
  );
}

const Header: React.FC = () => {
  const { user, logout } = useAuth();
  const router = useRouter();
  const pathname = usePathname() || '';
  const [open, setOpen] = useState(false);
  const [logoutFailed, setLogoutFailed] = useState(false);

  useEffect(() => {
    if (!open) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setOpen(false);
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open]);

  const handleLogout = async () => {
    try {
      await logout();
      router.push('/login');
    } catch {
      setLogoutFailed(true);
    }
  };

  if (!user) {
    return null;
  }
  const displayName = user.legalName?.trim() || user.username;
  const showOperations = canUseOperations(user);
  const close = () => setOpen(false);

  return (
    <>
      <div className='fixed inset-x-0 top-0 z-30 flex h-14 items-center justify-between border-b border-line bg-surface/95 px-4 backdrop-blur lg:hidden'>
        <button
          type='button'
          className='inline-flex h-9 w-9 items-center justify-center rounded-full text-ink hover:bg-[#f1ead9] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
          aria-expanded={open}
          aria-controls='app-nav'
          aria-label={open ? 'Close menu' : 'Menu'}
          onClick={() => setOpen(value => !value)}
        >
          {open ? (
            <X className='h-5 w-5' aria-hidden='true' />
          ) : (
            <Menu className='h-5 w-5' aria-hidden='true' />
          )}
        </button>
        <Link
          href='/dashboard'
          aria-label='Apex home'
          className='flex items-center gap-2 text-sm font-semibold tracking-tight text-ink'
        >
          <span
            className='flex h-7 w-7 items-center justify-center rounded-full bg-ink text-xs font-semibold text-[#d7b56a]'
            aria-hidden='true'
          >
            A
          </span>
          Apex
        </Link>
        <Link
          href='/notifications'
          aria-label='Notifications'
          className='inline-flex h-9 w-9 items-center justify-center rounded-full text-ink hover:bg-[#f1ead9] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
        >
          <Bell className='h-5 w-5' aria-hidden='true' />
        </Link>
      </div>

      {open && (
        <button
          type='button'
          aria-label='Close menu'
          className='fixed inset-0 z-30 bg-ink/40 lg:hidden'
          onClick={close}
        />
      )}

      <aside
        id='app-nav'
        className={`${open ? 'translate-x-0' : '-translate-x-full max-lg:invisible'} fixed inset-y-0 left-0 z-40 flex w-72 flex-col bg-ink text-canvas transition-transform lg:translate-x-0`}
      >
        <div className='px-6 pb-5 pt-6'>
          <Link
            href='/dashboard'
            className='flex items-center gap-3'
            onClick={close}
          >
            <span className='flex h-9 w-9 items-center justify-center rounded-full bg-[#d7b56a] text-sm font-semibold text-ink'>
              A
            </span>
            <span className='text-lg font-semibold tracking-tight'>
              Apex Banking
            </span>
          </Link>
        </div>

        {logoutFailed && (
          <p role='alert' className='mx-6 mb-4 text-sm text-red-200'>
            We couldn&apos;t log you out. Please try again.
          </p>
        )}

        <nav aria-label='Primary' className='flex-1 overflow-y-auto px-3 pb-4'>
          {groups.map(group => (
            <div key={group.label} className='mb-4'>
              <p className='px-3 pb-1.5 text-[11px] font-medium uppercase tracking-[0.16em] text-canvas/65'>
                {group.label}
              </p>
              <div className='space-y-0.5'>
                {group.links.map(link => (
                  <NavItem
                    key={link.href}
                    link={link}
                    pathname={pathname}
                    onNavigate={close}
                  />
                ))}
              </div>
            </div>
          ))}
          {showOperations && (
            <div className='mb-4'>
              <p className='px-3 pb-1.5 text-[11px] font-medium uppercase tracking-[0.16em] text-[#d7b56a]'>
                Operations
              </p>
              <div className='space-y-0.5'>
                {operations.map(link => (
                  <NavItem
                    key={link.href}
                    link={link}
                    pathname={pathname}
                    onNavigate={close}
                  />
                ))}
              </div>
            </div>
          )}
        </nav>

        <div className='border-t border-white/10 p-4'>
          <div className='flex items-center gap-3 px-2'>
            <span
              className='flex h-9 w-9 shrink-0 items-center justify-center rounded-full bg-white/10 text-xs font-semibold text-[#d7b56a]'
              aria-hidden='true'
            >
              {initials(displayName)}
            </span>
            <div className='min-w-0'>
              <p className='truncate text-sm font-medium'>{displayName}</p>
              <p className='flex items-center gap-1 text-xs text-canvas/60'>
                <Lock className='h-3 w-3' aria-hidden='true' />
                Secure session
              </p>
            </div>
          </div>
          <button
            type='button'
            onClick={handleLogout}
            className='mt-4 flex w-full items-center justify-center gap-2 rounded-full border border-white/20 px-4 py-2 text-sm font-medium text-canvas hover:bg-white/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#d7b56a]'
          >
            <LogOut className='h-4 w-4' aria-hidden='true' />
            Log out
          </button>
          <p className='mt-3 flex items-start gap-1.5 px-2 text-[11px] leading-snug text-canvas/65'>
            <ShieldCheck
              className='mt-px h-3.5 w-3.5 shrink-0'
              aria-hidden='true'
            />
            Apex will never ask for your password or a security code by phone,
            email or text.
          </p>
        </div>
      </aside>

      <nav
        aria-label='Quick links'
        className='fixed inset-x-0 bottom-0 z-20 grid grid-cols-5 border-t border-line bg-surface/95 pb-[env(safe-area-inset-bottom)] backdrop-blur lg:hidden'
      >
        {tabs.map(tab => {
          const current = isCurrent(pathname, tab.href);
          const Icon = tab.icon;
          return (
            <Link
              key={tab.href}
              href={tab.href}
              aria-current={current ? 'page' : undefined}
              className={`flex flex-col items-center gap-0.5 py-2 text-[11px] font-medium focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-brass ${
                current ? 'text-ink' : 'text-ink/65'
              }`}
            >
              <Icon
                className='h-5 w-5'
                strokeWidth={current ? 2.2 : 1.8}
                aria-hidden='true'
              />
              {tab.label}
            </Link>
          );
        })}
      </nav>
    </>
  );
};

export default Header;
