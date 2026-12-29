/*
**	Command & Conquer Generals Zero Hour(tm)
**	Copyright 2025 Electronic Arts Inc.
**
**	This program is free software: you can redistribute it and/or modify
**	it under the terms of the GNU General Public License as published by
**	the Free Software Foundation, either version 3 of the License, or
**	(at your option) any later version.
**
**	This program is distributed in the hope that it will be useful,
**	but WITHOUT ANY WARRANTY; without even the implied warranty of
**	MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
**	GNU General Public License for more details.
**
**	You should have received a copy of the GNU General Public License
**	along with this program.  If not, see <http://www.gnu.org/licenses/>.
*/

////////////////////////////////////////////////////////////////////////////////
//																																						//
//  (c) 2001-2003 Electronic Arts Inc.																				//
//																																						//
////////////////////////////////////////////////////////////////////////////////

// FILE: Udp.cpp //////////////////////////////////////////////////////////////
// Implementation of UDP socket wrapper class (taken from wnet lib)
// Author: Matthew D. Campbell, July 2001
///////////////////////////////////////////////////////////////////////////////

// SYSTEM INCLUDES ////////////////////////////////////////////////////////////
#include "PreRTS.h"	// This must go first in EVERY cpp file in the GameEngine

// USER INCLUDES //////////////////////////////////////////////////////////////
#include "Common/GameEngine.h"
//#include "GameNetwork/NetworkInterface.h"
#include "GameNetwork/udp.h"

// GeneralsZH Virtual-LAN UDP Bridge Hook (GZRG / GZPK framing over 127.0.0.1:bridge_port)
#include <unordered_map>
#include <mutex>
#include <cstdio>
#include <cstring>
#if defined(__ANDROID__)
#include <SDL3/SDL.h>
#endif

namespace {
struct BridgeSockInfo {
	UnsignedInt virtIP;
	UnsignedShort logicalPort;
	UnsignedShort bridgePort;
};
static std::mutex g_bridgeMutex;
static std::unordered_map<Int, BridgeSockInfo> g_bridgeSockets;

static bool readBridgeCfg(UnsignedInt &outIP, UnsignedShort &outPort)
{
	char cfgPath[1024];
#if defined(__ANDROID__)
	const char *base = SDL_GetAndroidInternalStoragePath();
	if (!base) return false;
	std::snprintf(cfgPath, sizeof(cfgPath), "%s/generals_bridge.cfg", base);
#else
	std::snprintf(cfgPath, sizeof(cfgPath), "generals_bridge.cfg");
#endif
	FILE *f = std::fopen(cfgPath, "r");
	if (!f) return false;
	char line[256];
	bool hasIP = false;
	unsigned short port = 18086;
	while (std::fgets(line, sizeof(line), f))
	{
		if (std::strncmp(line, "virtual_ip=", 11) == 0)
		{
			unsigned a=0, b=0, c=0, d=0;
			if (std::sscanf(line + 11, "%u.%u.%u.%u", &a, &b, &c, &d) == 4)
			{
				outIP = ((a & 0xFFu) << 24) | ((b & 0xFFu) << 16) | ((c & 0xFFu) << 8) | (d & 0xFFu);
				hasIP = true;
			}
		}
		else if (std::strncmp(line, "bridge_port=", 12) == 0)
		{
			unsigned p = 0;
			if (std::sscanf(line + 12, "%u", &p) == 1 && p > 0 && p < 65536)
				port = (UnsignedShort)p;
		}
	}
	std::fclose(f);
	outPort = port;
	return hasIP;
}

static bool getBridgeInfo(Int sockFd, BridgeSockInfo &out)
{
	std::lock_guard<std::mutex> lk(g_bridgeMutex);
	auto it = g_bridgeSockets.find(sockFd);
	if (it == g_bridgeSockets.end()) return false;
	out = it->second;
	return true;
}
} // namespace

#if defined(__ANDROID__)
#include <SDL3/SDL_system.h>
#include <jni.h>
#endif


//-------------------------------------------------------------------------

#ifdef DEBUG_LOGGING

#define CASE(x) case (x): return #x;

AsciiString GetWSAErrorString( Int error )
{
	switch (error)
	{
		CASE(WSABASEERR)
		CASE(WSAEINTR)
		CASE(WSAEBADF)
		CASE(WSAEACCES)
		CASE(WSAEFAULT)
		CASE(WSAEINVAL)
		CASE(WSAEMFILE)
		CASE(WSAEWOULDBLOCK)
		CASE(WSAEINPROGRESS)
		CASE(WSAEALREADY)
		CASE(WSAENOTSOCK)
		CASE(WSAEDESTADDRREQ)
		CASE(WSAEMSGSIZE)
		CASE(WSAEPROTOTYPE)
		CASE(WSAENOPROTOOPT)
		CASE(WSAEPROTONOSUPPORT)
		CASE(WSAESOCKTNOSUPPORT)
		CASE(WSAEOPNOTSUPP)
		CASE(WSAEPFNOSUPPORT)
		CASE(WSAEAFNOSUPPORT)
		CASE(WSAEADDRINUSE)
		CASE(WSAEADDRNOTAVAIL)
		CASE(WSAENETDOWN)
		CASE(WSAENETUNREACH)
		CASE(WSAENETRESET)
		CASE(WSAECONNABORTED)
		CASE(WSAECONNRESET)
		CASE(WSAENOBUFS)
		CASE(WSAEISCONN)
		CASE(WSAENOTCONN)
		CASE(WSAESHUTDOWN)
		CASE(WSAETOOMANYREFS)
		CASE(WSAETIMEDOUT)
		CASE(WSAECONNREFUSED)
		CASE(WSAELOOP)
		CASE(WSAENAMETOOLONG)
		CASE(WSAEHOSTDOWN)
		CASE(WSAEHOSTUNREACH)
		CASE(WSAENOTEMPTY)
		CASE(WSAEPROCLIM)
		CASE(WSAEUSERS)
		CASE(WSAEDQUOT)
		CASE(WSAESTALE)
		CASE(WSAEREMOTE)
		CASE(WSAEDISCON)
		CASE(WSASYSNOTREADY)
		CASE(WSAVERNOTSUPPORTED)
		CASE(WSANOTINITIALISED)
		CASE(WSAHOST_NOT_FOUND)
		CASE(WSATRY_AGAIN)
		CASE(WSANO_RECOVERY)
		CASE(WSANO_DATA)
		default:
		{
			AsciiString ret;
			ret.format("Not a Winsock error (%d)", error);
			return ret;
		}
	}
	return AsciiString::TheEmptyString; // will not be hit, ever.
}

#undef CASE

#endif // defined(RTS_DEBUG)

//-------------------------------------------------------------------------

UDP::UDP()
{
  fd=0;
#ifndef _WIN32
  bcastFd=-1;
#endif
}

UDP::~UDP()
{
	if (fd)
	{
		{
			std::lock_guard<std::mutex> lk(g_bridgeMutex);
			g_bridgeSockets.erase(fd);
		}
		closesocket(fd);
	}
#ifndef _WIN32
	SetBroadcastReceive(FALSE);
#endif
}

Int UDP::Bind(const char *Host,UnsignedShort port)
{
  struct hostent *hostStruct;
  struct in_addr *hostNode;

  if (isdigit(Host[0]))
    return ( Bind( ntohl(inet_addr(Host)), port) );

  hostStruct = gethostbyname(Host);
  if (hostStruct == nullptr)
    return (0);
  hostNode = (struct in_addr *) hostStruct->h_addr;
  return ( Bind(ntohl(hostNode->s_addr),port) );
}

// You must call bind, implicit binding is for sissies
//   Well... you can get implicit binding if you pass 0 for either arg
Int UDP::Bind(UnsignedInt IP,UnsignedShort Port)
{
  int retval;
  int status;
  const UnsignedInt origIP = IP;
  const UnsignedShort origPort = Port;

  // GeneralsZH Virtual-LAN bridge redirect
  {
    UnsignedInt bIP = 0;
    UnsignedShort bPort = 18086;
    if (readBridgeCfg(bIP, bPort) && (origIP == bIP || origIP == 0 || origPort == 8086 || origPort == 8088))
    {
      fd = socket(AF_INET, SOCK_DGRAM, DEFAULT_PROTOCOL);
      #ifdef _WIN32
      if (fd == SOCKET_ERROR) fd = -1;
      #endif
      if (fd == -1) return UNKNOWN;
      #ifdef _WIN32
      {
        BOOL bNewBehavior = FALSE;
        DWORD dwBytesReturned = 0;
        WSAIoctl(fd, 0x9800000C, &bNewBehavior, sizeof(bNewBehavior), nullptr, 0, &dwBytesReturned, nullptr, nullptr);
      }
      #endif
      struct sockaddr_in lb;
      std::memset(&lb, 0, sizeof(lb));
      lb.sin_family = AF_INET;
      lb.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
      lb.sin_port = 0;
      if (bind(fd, (struct sockaddr *)&lb, sizeof(lb)) == -1)
      {
        status = GetStatus();
        closesocket(fd);
        fd = 0;
        return status;
      }
      socklen_t nlen = sizeof(lb);
      getsockname(fd, (struct sockaddr *)&lb, &nlen);
      myIP = bIP;
      myPort = origPort ? origPort : ntohs(lb.sin_port);
      SetBlocking(FALSE);
      {
        std::lock_guard<std::mutex> lk(g_bridgeMutex);
        g_bridgeSockets[fd] = BridgeSockInfo{ bIP, myPort, bPort };
      }
      unsigned char reg[10];
      reg[0]='G'; reg[1]='Z'; reg[2]='R'; reg[3]='G';
      reg[4]=(unsigned char)((bIP>>24)&0xFF); reg[5]=(unsigned char)((bIP>>16)&0xFF);
      reg[6]=(unsigned char)((bIP>>8)&0xFF);  reg[7]=(unsigned char)(bIP&0xFF);
      reg[8]=(unsigned char)((myPort>>8)&0xFF); reg[9]=(unsigned char)(myPort&0xFF);
      struct sockaddr_in br;
      std::memset(&br, 0, sizeof(br));
      br.sin_family = AF_INET;
      br.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
      br.sin_port = htons(bPort);
      sendto(fd, (const char *)reg, 10, 0, (struct sockaddr *)&br, sizeof(br));
      return OK;
    }
  }

  IP=htonl(IP);
  Port=htons(Port);

  addr.sin_family=AF_INET;
  addr.sin_port=Port;
  addr.sin_addr.s_addr=IP;
  fd=socket(AF_INET,SOCK_DGRAM,DEFAULT_PROTOCOL);
  #ifdef _WIN32
  if (fd==SOCKET_ERROR)
    fd=-1;
  #endif
  if (fd==-1)
    return(UNKNOWN);

  retval=bind(fd,(struct sockaddr *)&addr,sizeof(addr));

  #ifdef _WIN32
  if (retval==SOCKET_ERROR)
	{
    retval=-1;
		m_lastError = WSAGetLastError();
	}
  #endif
  if (retval==-1)
  {
    status=GetStatus();
    //CERR("Bind failure (" << status << ") IP " << IP << " PORT " << Port )
    return(status);
  }

// GeneralsX @bugfix BenderAI 13/02/2026 Use socklen_t for POSIX socket functions (fighter19 pattern)
socklen_t namelen=sizeof(addr);
  retval=SetBlocking(FALSE);
  if (retval==-1)
    fprintf(stderr,"Couldn't set nonblocking mode!\n");

  return(OK);
}

Int UDP::getLocalAddr(UnsignedInt &ip, UnsignedShort &port)
{
  ip=myIP;
  port=myPort;
  return(OK);
}


// private function
Int UDP::SetBlocking(Int block)
{
  #ifdef _WIN32
   unsigned long flag=1;
   if (block)
     flag=0;
   int retval;
   retval=ioctlsocket(fd,FIONBIO,&flag);
   if (retval==SOCKET_ERROR)
     return(UNKNOWN);
   else
     return(OK);
  #else  // UNIX
   int flags = fcntl(fd, F_GETFL, 0);
   if (block==FALSE)          // set nonblocking
     flags |= O_NONBLOCK;
   else                       // set blocking
     flags &= ~(O_NONBLOCK);

   if (fcntl(fd, F_SETFL, flags) < 0)
   {
     return(UNKNOWN);
   }
   return(OK);
  #endif
}


Int UDP::Write(const unsigned char *msg,UnsignedInt len,UnsignedInt IP,UnsignedShort port)
{
  Int retval;
  struct sockaddr_in to;

  // This happens frequently
  if ((IP==0)||(port==0)) return(ADDRNOTAVAIL);

#ifdef _UNIX
  errno=0;
#endif
  to.sin_port=htons(port);
  to.sin_addr.s_addr=htonl(IP);
  to.sin_family=AF_INET;

  ClearStatus();
  {
    BridgeSockInfo bi;
    if (getBridgeInfo(fd, bi) && len <= 1900)
    {
      unsigned char pkt[2048];
      pkt[0]='G'; pkt[1]='Z'; pkt[2]='P'; pkt[3]='K';
      pkt[4]=(unsigned char)((bi.logicalPort>>8)&0xFF); pkt[5]=(unsigned char)(bi.logicalPort&0xFF);
      pkt[6]=(unsigned char)((IP>>24)&0xFF); pkt[7]=(unsigned char)((IP>>16)&0xFF);
      pkt[8]=(unsigned char)((IP>>8)&0xFF);  pkt[9]=(unsigned char)(IP&0xFF);
      pkt[10]=(unsigned char)((port>>8)&0xFF); pkt[11]=(unsigned char)(port&0xFF);
      std::memcpy(pkt + 12, msg, len);
      struct sockaddr_in br;
      std::memset(&br, 0, sizeof(br));
      br.sin_family = AF_INET;
      br.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
      br.sin_port = htons(bi.bridgePort);
      retval = sendto(fd, (const char *)pkt, len + 12, 0, (struct sockaddr *)&br, sizeof(br));
      if (retval >= 12) return (Int)len;
      return retval;
    }
  }
  retval=sendto(fd,(const char *)msg,len,0,(struct sockaddr *)&to,sizeof(to));
  #ifdef _WIN32
  if (retval==SOCKET_ERROR)
	{
    retval=-1;
		m_lastError = WSAGetLastError();
#ifdef DEBUG_LOGGING
		static Int errCount = 0;
#endif
		DEBUG_ASSERTLOG(errCount++ > 100, ("UDP::Write() - WSA error is %s", GetWSAErrorString(WSAGetLastError()).str()));
	}
  #endif

  return(retval);
}

Int UDP::Read(unsigned char *msg,UnsignedInt len,sockaddr_in *from)
{
  Int retval;
  // GeneralsX @bugfix BenderAI 13/02/2026 Use socklen_t for POSIX socket functions (fighter19 pattern)
  socklen_t alen=sizeof(sockaddr_in);
  {
    BridgeSockInfo bi;
    if (getBridgeInfo(fd, bi))
    {
      unsigned char pkt[2048];
      struct sockaddr_in lbFrom;
      socklen_t ll = sizeof(lbFrom);
      Int r = recvfrom(fd, (char *)pkt, sizeof(pkt), 0, (struct sockaddr *)&lbFrom, &ll);
      if (r < 0)
      {
        #ifdef _WIN32
        int wsaErr = WSAGetLastError();
        if (wsaErr == WSAEWOULDBLOCK || wsaErr == WSAECONNRESET) return 0;
        #else
        if (errno == EAGAIN || errno == EWOULDBLOCK) return 0;
        #endif
        return -1;
      }
      if (r >= 12 && pkt[0]=='G' && pkt[1]=='Z' && pkt[2]=='P' && pkt[3]=='K')
      {
        UnsignedInt srcIP = ((UnsignedInt)pkt[4]<<24)|((UnsignedInt)pkt[5]<<16)|((UnsignedInt)pkt[6]<<8)|(UnsignedInt)pkt[7];
        UnsignedShort srcPort = (UnsignedShort)(((UnsignedInt)pkt[8]<<8)|(UnsignedInt)pkt[9]);
        UnsignedInt payLen = (UnsignedInt)(r - 12);
        UnsignedInt copyLen = payLen < len ? payLen : len;
        std::memcpy(msg, pkt + 12, copyLen);
        if (from != nullptr)
        {
          std::memset(from, 0, sizeof(sockaddr_in));
          from->sin_family = AF_INET;
          from->sin_addr.s_addr = htonl(srcIP);
          from->sin_port = htons(srcPort);
        }
        return (Int)copyLen;
      }
      return 0;
    }
  }

  if (from!=nullptr)
  {
    retval=recvfrom(fd,(char *)msg,len,0,(struct sockaddr *)from,&alen);
    #ifdef _WIN32
    if (retval == SOCKET_ERROR)
		{
			if (WSAGetLastError() != WSAEWOULDBLOCK)
			{
				// failing because of a blocking error isn't really such a bad thing.
				m_lastError = WSAGetLastError();
#ifdef DEBUG_LOGGING
				static Int errCount = 0;
#endif
				DEBUG_ASSERTLOG(errCount++ > 100, ("UDP::Read() - WSA error is %s", GetWSAErrorString(WSAGetLastError()).str()));
				retval = -1;
			} else {
				retval = 0;
			}
		}
    #endif
  }
  else
  {
    retval=recvfrom(fd,(char *)msg,len,0,nullptr,nullptr);
    #ifdef _WIN32
    if (retval==SOCKET_ERROR)
		{
			if (WSAGetLastError() != WSAEWOULDBLOCK)
			{
				// failing because of a blocking error isn't really such a bad thing.
				m_lastError = WSAGetLastError();
#ifdef DEBUG_LOGGING
				static Int errCount = 0;
#endif
				DEBUG_ASSERTLOG(errCount++ > 100, ("UDP::Read() - WSA error is %s", GetWSAErrorString(WSAGetLastError()).str()));
				retval = -1;
			} else {
				retval = 0;
			}
		}
    #endif
  }
#ifndef _WIN32
  // GeneralsX @bugfix Android LAN: nothing on the unicast socket, try the broadcast one
  if (retval <= 0 && bcastFd != -1)
  {
    Int bret = from != nullptr
      ? recvfrom(bcastFd, (char *)msg, len, 0, (struct sockaddr *)from, &alen)
      : recvfrom(bcastFd, (char *)msg, len, 0, nullptr, nullptr);
    if (bret > 0)
      retval = bret;
  }
#endif
  return(retval);
}


void UDP::ClearStatus()
{
  #ifndef _WIN32
  errno=0;
  #endif

	m_lastError = 0;
}

UDP::sockStat UDP::GetStatus()
{
	Int status = m_lastError;
 #ifdef _WIN32
  //int status=WSAGetLastError();
  switch (status) {
    case NO_ERROR:
      return OK;
    case WSAEINTR:
      return INTR;
    case WSAEINPROGRESS:
      return INPROGRESS;
    case WSAECONNREFUSED:
      return CONNREFUSED;
    case WSAEINVAL:
      return INVAL;
    case WSAEISCONN:
      return ISCONN;
    case WSAENOTSOCK:
      return NOTSOCK;
    case WSAETIMEDOUT:
      return TIMEDOUT;
    case WSAEALREADY:
      return ALREADY;
    case WSAEWOULDBLOCK:
      return WOULDBLOCK;
    case WSAEBADF:
      return BADF;
    default:
      return (UDP::sockStat)status;
  }
 #else
  //int status=errno;
  switch (status) {
    case 0:
      return OK;
    case EINTR:
      return INTR;
    case EINPROGRESS:
      return INPROGRESS;
    case ECONNREFUSED:
      return CONNREFUSED;
    case EINVAL:
      return INVAL;
    case EISCONN:
      return ISCONN;
    case ENOTSOCK:
      return NOTSOCK;
    case ETIMEDOUT:
      return TIMEDOUT;
    case EALREADY:
      return ALREADY;
    case EAGAIN:
      return AGAIN;
    // GeneralsX @bugfix BenderAI 13/02/2026 EWOULDBLOCK == EAGAIN on Linux (duplicate case)
    #if EAGAIN != EWOULDBLOCK
    case EWOULDBLOCK:
      return WOULDBLOCK;
    #endif
    case EBADF:
      return BADF;
    default:
      return UNKNOWN;
  }
 #endif
}



/*
//
// Wait for net activity on this socket
//
int UDP::Wait(Int sec,Int usec,fd_set &returnSet)
{
  fd_set inputSet;

  FD_ZERO(&inputSet);
  FD_SET(fd,&inputSet);

  return(Wait(sec,usec,inputSet,returnSet));
}
*/

/*
//
// Wait for net activity on a list of sockets
//
int UDP::Wait(Int sec,Int usec,fd_set &givenSet,fd_set &returnSet)
{
  Wtime        timeout,timenow,timethen;
  fd_set       backupSet;
  int          retval=0,done,givenMax;
  Bool         noTimeout=FALSE;
  timeval      tv;

  returnSet=givenSet;
  backupSet=returnSet;

  if ((sec==-1)&&(usec==-1))
    noTimeout=TRUE;

  timeout.SetSec(sec);
  timeout.SetUsec(usec);
  timethen+=timeout;

  givenMax=fd;
  for (UnsignedInt i=0; i<(sizeof(fd_set)*8); i++)   // i=maxFD+1
  {
    if (FD_ISSET(i,&givenSet))
      givenMax=i;
  }
  ///DBGMSG("WAIT  fd="<<fd<<"  givenMax="<<givenMax);

  done=0;
  while( ! done)
  {
    if (noTimeout)
      retval=select(givenMax+1,&returnSet,0,0,nullptr);
    else
    {
      timeout.GetTimevalMT(tv);
      retval=select(givenMax+1,&returnSet,0,0,&tv);
    }

    if (retval>=0)
      done=1;

    else if ((retval==-1)&&(errno==EINTR))  // in case of signal
    {
      if (noTimeout==FALSE)
      {
        timenow.Update();
        timeout=timethen-timenow;
      }
      if ((noTimeout==FALSE)&&(timenow.GetSec()==0)&&(timenow.GetUsec()==0))
        done=1;
      else
        returnSet=backupSet;
    }
    else  // maybe out of memory?
    {
      done=1;
    }
  }
  ///DBGMSG("Wait retval: "<<retval);
  return(retval);
}
*/




// Set the kernel buffer sizes for incoming, and outgoing packets
//
// Linux seems to have a buffer max of 32767 bytes for this,
//  (which is the default). If you try and set the size to
//  greater than the default it just sets it to 32767.

Int UDP::SetInputBuffer(UnsignedInt bytes)
{
   int retval,arg=bytes;

   retval=setsockopt(fd,SOL_SOCKET,SO_RCVBUF,
     (char *)&arg,sizeof(int));
   if (retval==0)
     return(TRUE);
   else
     return(FALSE);
}

// Same note goes for the output buffer

Int UDP::SetOutputBuffer(UnsignedInt bytes)
{
   int retval,arg=bytes;

   retval=setsockopt(fd,SOL_SOCKET,SO_SNDBUF,
     (char *)&arg,sizeof(int));
   if (retval==0)
     return(TRUE);
   else
     return(FALSE);
}

// Get the system buffer sizes

int UDP::GetInputBuffer()
{
   int retval,arg=0;
   // GeneralsX @bugfix BenderAI 13/02/2026 Use socklen_t for POSIX socket functions (fighter19 pattern)
   socklen_t len=sizeof(int);

   retval=getsockopt(fd,SOL_SOCKET,SO_RCVBUF,
     (char *)&arg,&len);
   return(arg);
}


int UDP::GetOutputBuffer()
{
   int retval,arg=0;
   // GeneralsX @bugfix BenderAI 13/02/2026 Use socklen_t for POSIX socket functions (fighter19 pattern)
   socklen_t len=sizeof(int);

   retval=getsockopt(fd,SOL_SOCKET,SO_SNDBUF,
     (char *)&arg,&len);
   return(arg);
}

Int UDP::AllowBroadcasts(Bool status)
{
	int retval;
	BOOL val = status;
	retval = setsockopt(fd, SOL_SOCKET, SO_BROADCAST, (char *)&val, sizeof(BOOL));
#ifndef _WIN32
	// Only the LAN lobby enables broadcasts, so this scopes the extra socket (and on
	// Android the Wi-Fi multicast lock) to the LAN lobby and LAN matches.
	SetBroadcastReceive(status);
#endif
	if (retval == 0)
		return TRUE;
	else
		return FALSE;
}

#ifndef _WIN32
#if defined(__ANDROID__)
// GeneralsX @bugfix Android LAN: many Wi-Fi drivers drop broadcast frames to save
// power unless an app holds a WifiManager.MulticastLock. GeneralsZHActivity owns the
// reference-counted lock; each open broadcast socket holds one reference.
static void setAndroidLanMulticastLock(Bool held)
{
	JNIEnv *jni = static_cast<JNIEnv *>(SDL_GetAndroidJNIEnv());
	jobject activity = static_cast<jobject>(SDL_GetAndroidActivity());
	if (jni == nullptr || activity == nullptr)
		return;
	jclass activityClass = jni->GetObjectClass(activity);
	jmethodID method = jni->GetMethodID(activityClass, "setLanMulticastLock", "(Z)V");
	if (method != nullptr)
		jni->CallVoidMethod(activity, method, held ? JNI_TRUE : JNI_FALSE);
	if (jni->ExceptionCheck())
		jni->ExceptionClear();
	jni->DeleteLocalRef(activityClass);
	jni->DeleteLocalRef(activity);
}
#endif

// GeneralsX @bugfix Android LAN: Winsock delivers broadcasts to a socket bound to a
// unicast address, POSIX does not, so LAN lobby announcements (sent to
// 255.255.255.255) never arrived and no games were listed. Catch them on a second,
// receive-only socket bound to the broadcast address. Sends stay on fd, so broadcasts
// still leave through the interface of the chosen local IP.
void UDP::SetBroadcastReceive(Bool enable)
{
	if (!enable)
	{
		if (bcastFd != -1)
		{
			close(bcastFd);
			bcastFd = -1;
#if defined(__ANDROID__)
			setAndroidLanMulticastLock(FALSE);
#endif
		}
		return;
	}
	// already open, not bound yet, or bound to INADDR_ANY (which receives broadcasts)
	if (bcastFd != -1 || fd <= 0 || addr.sin_addr.s_addr == htonl(INADDR_ANY))
		return;

	Int b = socket(AF_INET, SOCK_DGRAM, DEFAULT_PROTOCOL);
	if (b == -1)
		return;
	int one = 1;
	setsockopt(b, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
	struct sockaddr_in baddr = addr;
	baddr.sin_addr.s_addr = htonl(INADDR_BROADCAST);
	if (bind(b, (struct sockaddr *)&baddr, sizeof(baddr)) != 0 ||
	    fcntl(b, F_SETFL, fcntl(b, F_GETFL, 0) | O_NONBLOCK) != 0)
	{
		close(b);
		return;
	}
	bcastFd = b;
#if defined(__ANDROID__)
	setAndroidLanMulticastLock(TRUE);
#endif
}
#endif
