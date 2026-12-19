'use client';

import React from 'react';
import Header from './Header';

interface AuthenticatedLayoutProps {
  children: React.ReactNode;
}

const AuthenticatedLayout: React.FC<AuthenticatedLayoutProps> = ({
  children,
}) => {
  return (
    <div className='min-h-screen bg-canvas text-ink'>
      <a
        href='#main-content'
        className='sr-only z-50 rounded-full bg-ink px-4 py-2 text-sm text-canvas focus:not-sr-only focus:fixed focus:left-4 focus:top-4'
      >
        Skip to main content
      </a>
      <Header />
      <div className='lg:pl-72'>
        <main
          id='main-content'
          className='min-h-screen px-4 pb-28 pt-20 sm:px-6 lg:px-10 lg:pb-12 lg:pt-10'
        >
          {children}
        </main>
      </div>
    </div>
  );
};

export default AuthenticatedLayout;
