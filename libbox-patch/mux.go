// Replaces sing-box's common/mux/client.go. Vision does not work with multiplex, and the app never
// enables it, so the sing-mux client (with yamux and smux) is left out of the binary.
package mux

import (
	"context"
	"net"

	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type Client struct{}

func NewClientWithOptions(dialer N.Dialer, logger logger.Logger, options option.OutboundMultiplexOptions) (*Client, error) {
	if options.Enabled {
		return nil, E.New("multiplex is not included in this build")
	}
	return nil, nil
}

func (c *Client) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return nil, E.New("multiplex is not included in this build")
}

func (c *Client) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, E.New("multiplex is not included in this build")
}

func (c *Client) Reset()       {}
func (c *Client) Close() error { return nil }

func (c *Client) SetKeepIdleConnections(keep bool) {}
func (c *Client) CloseIdleConnections()            {}
